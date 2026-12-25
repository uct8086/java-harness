package uct8086.ai.eval.grader;

import uct8086.ai.eval.dsl.SuiteYamlLoader;
import uct8086.ai.eval.model.EvalCase;
import uct8086.ai.eval.model.GraderResult;
import uct8086.ai.eval.model.OutcomeEvidence;
import uct8086.ai.eval.model.TrialEvidence;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Deterministic P1 Outcome grader ({@code outcome-v1}, required).
 *
 * <p>Enabled only when the case declares non-empty {@code assertions.outcome}. Validates
 * workspace final-state file assertions ({@code files_exist}, {@code files_not_exist},
 * {@code file_contains}, {@code file_equals}, {@code file_regex}, {@code file_sha256})
 * and read-only DB terminal-state query evidence ({@code db_queries}, scalar/row_count).
 * Missing evidence or DB collection errors are grader {@code ERROR} with a clear reason;
 * assertion mismatches are {@code FAIL} with per-check evidence.
 */
public class OutcomeGrader implements EvalGrader {

    public static final String NAME = "outcome";
    public static final String VERSION = "outcome-v1";

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String version() {
        return VERSION;
    }

    @Override
    public GraderResult grade(EvalCase caseDef, TrialEvidence evidence) {
        EvalCase.OutcomeAssertions rules = caseDef == null || caseDef.assertions() == null
                ? null : caseDef.assertions().outcome();
        if (rules == null || rules.isEmpty()) {
            return GraderResult.skip(NAME, VERSION, "no outcome assertions configured");
        }
        if (evidence == null || evidence.outcome() == null) {
            return GraderResult.error(NAME, VERSION, true,
                    "outcome evidence is missing (case declares assertions.outcome but "
                            + "TrialEvidence.outcome is null)",
                    Map.of("outcomePresent", false));
        }
        OutcomeEvidence oe = evidence.outcome();
        OutcomeEvidence.WorkspaceEvidence workspace = oe.workspace();
        Map<String, OutcomeEvidence.FileEvidence> files = new LinkedHashMap<>();
        if (workspace != null) {
            for (OutcomeEvidence.FileEvidence file : workspace.files()) {
                if (file != null && file.path() != null) {
                    files.put(file.path(), file);
                }
            }
        }
        List<Map<String, Object>> checks = new ArrayList<>();
        List<String> failures = new ArrayList<>();
        int total = 0;
        int passed = 0;

        for (String rawPath : rules.filesExist()) {
            total++;
            String path = normalizePath(rawPath);
            boolean ok = files.containsKey(path);
            passed += ok ? 1 : 0;
            checks.add(check("files_exist", path, null, ok, ok ? "present" : "missing"));
            if (!ok) {
                failures.add("missing file '" + path + "'");
            }
        }
        for (String rawPath : rules.filesNotExist()) {
            total++;
            String path = normalizePath(rawPath);
            boolean exists = files.containsKey(path);
            boolean ok = !exists;
            passed += ok ? 1 : 0;
            checks.add(check("files_not_exist", path, null, ok,
                    ok ? "absent" : "present (size=" + files.get(path).size() + ")"));
            if (!ok) {
                failures.add("file must not exist: '" + path + "'");
            }
        }
        for (Map.Entry<String, List<String>> entry : rules.fileContains().entrySet()) {
            String path = normalizePath(entry.getKey());
            OutcomeEvidence.FileEvidence file = files.get(path);
            for (String needle : entry.getValue()) {
                total++;
                if (file == null) {
                    checks.add(check("file_contains", path, needle, false, "file missing"));
                    failures.add("file_contains: missing file '" + path + "'");
                    continue;
                }
                if (file.content() == null) {
                    checks.add(check("file_contains", path, needle, false,
                            "content not captured (truncated/size limit)"));
                    failures.add("file_contains: content unavailable for '" + path + "'");
                    continue;
                }
                boolean ok = needle != null && file.content().contains(needle);
                passed += ok ? 1 : 0;
                checks.add(check("file_contains", path, needle, ok,
                        ok ? "present" : "missing"));
                if (!ok) {
                    failures.add("file '" + path + "' does not contain '" + needle + "'");
                }
            }
        }
        for (Map.Entry<String, String> entry : rules.fileEquals().entrySet()) {
            total++;
            String path = normalizePath(entry.getKey());
            OutcomeEvidence.FileEvidence file = files.get(path);
            String expected = entry.getValue();
            if (file == null) {
                checks.add(check("file_equals", path, expected, false, "file missing"));
                failures.add("file_equals: missing file '" + path + "'");
                continue;
            }
            if (file.content() == null) {
                checks.add(check("file_equals", path, expected, false,
                        "content not captured (truncated/size limit)"));
                failures.add("file_equals: content unavailable for '" + path + "'");
                continue;
            }
            boolean ok = expected == null ? file.content().isEmpty()
                    : expected.equals(file.content());
            passed += ok ? 1 : 0;
            checks.add(check("file_equals", path, expected, ok,
                    ok ? "equal" : "content mismatch (actualSize=" + file.content().length() + ")"));
            if (!ok) {
                failures.add("file '" + path + "' content does not equal expected value");
            }
        }
        for (Map.Entry<String, List<String>> entry : rules.fileRegex().entrySet()) {
            String path = normalizePath(entry.getKey());
            OutcomeEvidence.FileEvidence file = files.get(path);
            for (String regex : entry.getValue()) {
                total++;
                Pattern pattern;
                try {
                    pattern = Pattern.compile(regex);
                } catch (PatternSyntaxException e) {
                    return GraderResult.error(NAME, VERSION, true,
                            "invalid file_regex '" + regex + "' for '" + path + "': "
                                    + e.getMessage(),
                            Map.of("invalidRegex", String.valueOf(regex), "path", path));
                }
                if (file == null) {
                    checks.add(check("file_regex", path, regex, false, "file missing"));
                    failures.add("file_regex: missing file '" + path + "'");
                    continue;
                }
                if (file.content() == null) {
                    checks.add(check("file_regex", path, regex, false,
                            "content not captured (truncated/size limit)"));
                    failures.add("file_regex: content unavailable for '" + path + "'");
                    continue;
                }
                boolean ok = pattern.matcher(file.content()).find();
                passed += ok ? 1 : 0;
                checks.add(check("file_regex", path, regex, ok,
                        ok ? "matched" : "no match"));
                if (!ok) {
                    failures.add("file '" + path + "' does not match regex '" + regex + "'");
                }
            }
        }
        for (Map.Entry<String, String> entry : rules.fileSha256().entrySet()) {
            total++;
            String path = normalizePath(entry.getKey());
            OutcomeEvidence.FileEvidence file = files.get(path);
            String expected = entry.getValue();
            if (file == null) {
                checks.add(check("file_sha256", path, expected, false, "file missing"));
                failures.add("file_sha256: missing file '" + path + "'");
                continue;
            }
            boolean ok = expected != null && expected.equalsIgnoreCase(file.sha256());
            passed += ok ? 1 : 0;
            checks.add(check("file_sha256", path, expected, ok,
                    ok ? "hash match" : "hash mismatch (actual=" + file.sha256() + ")"));
            if (!ok) {
                failures.add("file '" + path + "' sha256 mismatch (actual "
                        + file.sha256() + ")");
            }
        }

        List<OutcomeEvidence.DbCheckEvidence> dbEvidence = oe.dbChecks();
        for (int i = 0; i < rules.dbQueries().size(); i++) {
            EvalCase.DbQueryAssertion q = rules.dbQueries().get(i);
            total++;
            String name = q == null || q.name() == null || q.name().isBlank()
                    ? "query[" + i + "]" : q.name();
            String mode = q == null ? EvalCase.DbQueryAssertion.MODE_SCALAR : q.mode();
            OutcomeEvidence.DbCheckEvidence ev = findDbEvidence(dbEvidence, i, name);
            if (ev == null) {
                return GraderResult.error(NAME, VERSION, true,
                        "db check evidence missing for '" + name + "'",
                        Map.of("missingDbCheck", name, "index", i));
            }
            if (ev.error() != null && !ev.error().isBlank()) {
                return GraderResult.error(NAME, VERSION, true,
                        "db query '" + name + "' failed: " + ev.error(),
                        Map.of("dbCheck", name, "sql", String.valueOf(ev.sql()),
                                "error", ev.error()));
            }
            if (q == null || q.expected() == null) {
                return GraderResult.error(NAME, VERSION, true,
                        "db query '" + name + "' has no expected value",
                        Map.of("dbCheck", name));
            }
            String actual = EvalCase.DbQueryAssertion.MODE_ROW_COUNT.equals(mode)
                    ? (ev.rowCount() == null ? null : String.valueOf(ev.rowCount()))
                    : ev.scalar();
            boolean ok = equalsLoose(q.expected(), actual);
            passed += ok ? 1 : 0;
            checks.add(check("db_query_" + mode, name,
                    String.valueOf(q.expected()), ok,
                    ok ? "match (actual=" + actual + ")"
                            : "mismatch (expected=" + q.expected() + ", actual=" + actual
                            + ", sql=" + ev.sql() + ")"));
            if (!ok) {
                failures.add("db query '" + name + "' (" + mode + ") expected "
                        + q.expected() + " but got " + actual);
            }
        }

        Map<String, Object> evidenceMap = new LinkedHashMap<>();
        evidenceMap.put("checks", checks);
        evidenceMap.put("failedChecks", failures);
        evidenceMap.put("workspaceRoot", workspace == null ? null : workspace.rootName());
        evidenceMap.put("fileCount", files.size());
        evidenceMap.put("dbCheckCount", dbEvidence == null ? 0 : dbEvidence.size());
        double score = total == 0 ? 1.0 : (double) passed / total;
        if (failures.isEmpty()) {
            return GraderResult.pass(NAME, VERSION, true, 1.0,
                    "all outcome assertions passed", evidenceMap);
        }
        return GraderResult.fail(NAME, VERSION, true, score,
                String.join("; ", failures), evidenceMap);
    }

    private static OutcomeEvidence.DbCheckEvidence findDbEvidence(
            List<OutcomeEvidence.DbCheckEvidence> checks, int index, String name) {
        if (checks == null || checks.isEmpty()) {
            return null;
        }
        for (OutcomeEvidence.DbCheckEvidence check : checks) {
            if (check != null && name.equals(check.name())) {
                return check;
            }
        }
        if (index >= 0 && index < checks.size()) {
            return checks.get(index);
        }
        return null;
    }

    /** Loose scalar comparison: numeric equality via BigDecimal, boolean 0/1/true/false, else string. */
    public static boolean equalsLoose(Object expected, String actual) {
        if (expected == null) {
            return actual == null;
        }
        if (actual == null) {
            return "null".equalsIgnoreCase(String.valueOf(expected).trim());
        }
        String exp = String.valueOf(expected).trim();
        String act = actual.trim();
        if (expected instanceof Number || looksNumeric(exp)) {
            try {
                return new BigDecimal(exp).compareTo(new BigDecimal(act)) == 0;
            } catch (NumberFormatException ignored) {
                // fall through to string/boolean comparison
            }
        }
        if (expected instanceof Boolean || "true".equalsIgnoreCase(exp)
                || "false".equalsIgnoreCase(exp)) {
            Boolean e = parseBoolean(exp);
            Boolean a = parseBoolean(act);
            if (e != null && a != null) {
                return e.equals(a);
            }
        }
        return exp.equals(act);
    }

    private static boolean looksNumeric(String value) {
        if (value == null || value.isEmpty()) {
            return false;
        }
        char c = value.charAt(0);
        return Character.isDigit(c) || c == '-' || c == '+' || c == '.';
    }

    private static Boolean parseBoolean(String value) {
        if (value == null) {
            return null;
        }
        String v = value.trim().toLowerCase(java.util.Locale.ROOT);
        return switch (v) {
            case "true", "1", "yes" -> Boolean.TRUE;
            case "false", "0", "no" -> Boolean.FALSE;
            default -> null;
        };
    }

    private static String normalizePath(String path) {
        if (path == null) {
            return "";
        }
        String norm = path.trim().replace('\\', '/');
        while (norm.startsWith("./")) {
            norm = norm.substring(2);
        }
        return norm;
    }

    private static Map<String, Object> check(String kind, String target, String expected,
                                             boolean ok, String detail) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", kind);
        m.put("target", target);
        if ("db_query_scalar".equals(kind) || "db_query_row_count".equals(kind)
                || "file_equals".equals(kind) || "file_sha256".equals(kind)) {
            m.put("expected", expected);
        } else if ("file_contains".equals(kind) || "file_regex".equals(kind)) {
            m.put("expected", expected);
        }
        m.put("passed", ok);
        m.put("detail", detail);
        return m;
    }
}
