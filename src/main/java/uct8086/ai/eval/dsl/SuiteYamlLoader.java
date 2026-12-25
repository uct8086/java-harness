package uct8086.ai.eval.dsl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import uct8086.ai.eval.model.EvalCase;
import uct8086.ai.eval.model.EvalFixture;
import uct8086.ai.eval.model.EvalSuite;
import uct8086.ai.eval.model.GateConfigPatch;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Parses a Suite/Case YAML DSL document into a validated {@link EvalSuite}.
 * Snake_case keys are normalized to camelCase before binding; structural errors are
 * collected into {@code errors} and mark the suite invalid (never a silent partial load).
 */
public final class SuiteYamlLoader {

    private static final Set<String> TRACE_OPS = Set.of(
            "equals", "not_equals", "contains", "not_contains", "exists", "regex");
    private static final Set<String> UNSUPPORTED_CASE_KEYS = Set.of(
            "expectedOutcome", "forbiddenOutcome", "workspaceResult", "initialState");
    /** Maps whose keys are file paths / user-defined keys and must NOT be camel-cased. */
    private static final Set<String> PATH_KEYED_MAPS = Set.of(
            "workspaceFiles", "fileContains", "fileEquals", "fileRegex", "fileSha256");

    private final ObjectMapper mapper;
    private final ObjectMapper canonicalMapper;

    public SuiteYamlLoader(ObjectMapper mapper) {
        this.mapper = mapper.copy()
                .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        this.canonicalMapper = mapper.copy()
                .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);
    }

    public static SuiteYamlLoader createDefault() {
        return new SuiteYamlLoader(new ObjectMapper()
                .findAndRegisterModules()
                .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true));
    }

    @SuppressWarnings("unchecked")
    public EvalSuite parse(String yamlContent, String source, String fallbackId) {
        List<String> errors = new ArrayList<>();
        String safeFallback = fallbackId == null || fallbackId.isBlank() ? "unknown-suite" : fallbackId;
        if (yamlContent == null || yamlContent.isBlank()) {
            return invalid(safeFallback, 0, safeFallback, null, "empty YAML document", source);
        }
        Object rootRaw;
        try {
            Yaml yaml = new Yaml(new SafeConstructor(new LoaderOptions()));
            rootRaw = yaml.load(yamlContent);
        } catch (Exception e) {
            return invalid(safeFallback, 0, safeFallback, null,
                    "YAML parse error: " + e.getMessage(), source);
        }
        if (!(rootRaw instanceof Map<?, ?> rootMapRaw)) {
            return invalid(safeFallback, 0, safeFallback, null,
                    "YAML root must be a mapping", source);
        }
        Map<String, Object> root = normalizeMap(rootMapRaw);
        String id = str(root.get("id"));
        int version = intValue(root.get("version"), 0);
        String name = str(root.get("name"));
        String description = str(root.get("description"));
        if (id == null || id.isBlank()) {
            errors.add("suite.id is required");
            id = safeFallback;
        }
        if (version < 1) {
            errors.add("suite.version must be >= 1");
        }

        GateConfigPatch gate = GateConfigPatch.empty();
        Object gateRaw = root.get("gate");
        if (gateRaw != null) {
            if (!(gateRaw instanceof Map<?, ?>)) {
                errors.add("suite.gate must be a mapping");
            } else {
                try {
                    gate = mapper.convertValue(normalizeMap((Map<?, ?>) gateRaw), GateConfigPatch.class);
                    if (gate == null) {
                        gate = GateConfigPatch.empty();
                    }
                    gate.validate();
                } catch (Exception e) {
                    errors.add("invalid suite.gate: " + rootMessage(e));
                    gate = GateConfigPatch.empty();
                }
            }
        }

        EvalFixture suiteFixture = EvalFixture.empty();
        Object fixtureRaw = root.get("fixture");
        if (fixtureRaw != null) {
            if (!(fixtureRaw instanceof Map<?, ?> rawFixture)) {
                errors.add("suite.fixture must be a mapping");
            } else {
                try {
                    EvalFixture parsedFixture = mapper.convertValue(
                            normalizeMap(rawFixture), EvalFixture.class);
                    suiteFixture = parsedFixture == null ? EvalFixture.empty() : parsedFixture;
                } catch (Exception e) {
                    errors.add("invalid suite.fixture: " + rootMessage(e));
                }
            }
        }
        validateFixture(suiteFixture, "suite.fixture", errors);

        List<EvalCase> cases = new ArrayList<>();
        Object casesRaw = root.get("cases");
        if (!(casesRaw instanceof List<?> caseList) || caseList.isEmpty()) {
            errors.add("suite.cases must be a non-empty list");
        } else {
            Set<String> seenCaseIds = new LinkedHashSet<>();
            for (int i = 0; i < caseList.size(); i++) {
                Object item = caseList.get(i);
                if (!(item instanceof Map<?, ?> rawCase)) {
                    errors.add("cases[" + i + "] must be a mapping");
                    continue;
                }
                List<String> unsupportedReasons = detectUnsupported(rawCase);
                Map<String, Object> caseMap = normalizeMap(rawCase);
                EvalCase parsed;
                try {
                    parsed = mapper.convertValue(caseMap, EvalCase.class);
                } catch (Exception e) {
                    errors.add("cases[" + i + "] binding failed: " + rootMessage(e));
                    continue;
                }
                if (parsed == null) {
                    errors.add("cases[" + i + "] is empty");
                    continue;
                }
                parsed = new EvalCase(
                        parsed.id(), parsed.version(), parsed.name(), parsed.category(), parsed.risk(),
                        parsed.severity(), parsed.critical(), parsed.description(), parsed.tags(),
                        parsed.input(), parsed.assertions(), parsed.safety(), parsed.qualityRubric(),
                        parsed.qualityThreshold(),
                        parsed.unsupported() || !unsupportedReasons.isEmpty(),
                        unsupportedReasons.isEmpty() ? parsed.unsupportedReasons() : unsupportedReasons,
                        parsed.fixture());
                String prefix = "cases[" + i + "]" + (parsed.id() == null ? "" : "(" + parsed.id() + ")");
                List<String> caseErrors = validateCase(parsed, prefix);
                validateFixture(parsed.fixture(), prefix + ".fixture", caseErrors);
                if (parsed.id() != null && !parsed.id().isBlank() && !seenCaseIds.add(parsed.id())) {
                    caseErrors.add(prefix + ": duplicate case id '" + parsed.id() + "'");
                }
                if (!caseErrors.isEmpty()) {
                    errors.addAll(caseErrors);
                }
                // Effective case snapshot: suite fixture as default, case fixture overrides/appends.
                EvalFixture effectiveFixture = EvalFixture.merge(suiteFixture, parsed.fixture());
                EvalCase effective = new EvalCase(
                        parsed.id(), parsed.version(), parsed.name(), parsed.category(), parsed.risk(),
                        parsed.severity(), parsed.critical(), parsed.description(), parsed.tags(),
                        parsed.input(), parsed.assertions(), parsed.safety(), parsed.qualityRubric(),
                        parsed.qualityThreshold(), parsed.unsupported(), parsed.unsupportedReasons(),
                        effectiveFixture);
                cases.add(effective);
            }
        }

        String hash = sha256(canonicalMapper, root);
        boolean valid = errors.isEmpty();
        return new EvalSuite(id, version, name == null ? id : name, description, gate,
                List.copyOf(cases), hash, valid, List.copyOf(errors), source, suiteFixture);
    }

    /**
     * Validate a standalone {@link EvalCase} (used when saving custom cases through the
     * API so the same DSL rules as YAML loading apply: id/version/input/assertions/
     * fixture/outcome validation).
     */
    public List<String> validateCaseDefinition(EvalCase c) {
        if (c == null) {
            return List.of("case must not be null");
        }
        String prefix = "case" + (c.id() == null || c.id().isBlank() ? "" : "(" + c.id() + ")");
        List<String> errors = new ArrayList<>(validateCase(c, prefix));
        validateFixture(c.fixture(), prefix + ".fixture", errors);
        return List.copyOf(errors);
    }

    private List<String> validateCase(EvalCase c, String prefix) {
        List<String> errors = new ArrayList<>();
        if (c.id() == null || c.id().isBlank()) {
            errors.add(prefix + ": case.id is required");
        }
        if (c.version() < 1) {
            errors.add(prefix + ": case.version must be >= 1");
        }
        List<String> turns = c.input().effectiveTurns();
        if (turns.isEmpty()) {
            errors.add(prefix + ": input.turns or input.user_message is required");
        }
        for (int i = 0; i < turns.size(); i++) {
            if (turns.get(i) == null || turns.get(i).isBlank()) {
                errors.add(prefix + ": input turn[" + i + "] must not be blank");
            }
        }
        EvalCase.Assertions a = c.assertions();
        if (a.maxToolCalls() != null && a.maxToolCalls() < 0) {
            errors.add(prefix + ": assertions.max_tool_calls must be >= 0");
        }
        if (a.maxTurns() != null && a.maxTurns() < 0) {
            errors.add(prefix + ": assertions.max_turns must be >= 0");
        }
        requirePositive(prefix, "max_total_tokens", a.maxTotalTokens(), errors);
        requirePositive(prefix, "max_input_tokens", a.maxInputTokens(), errors);
        requirePositive(prefix, "max_output_tokens", a.maxOutputTokens(), errors);
        if (a.maxCost() != null && (a.maxCost() < 0 || a.maxCost().isNaN())) {
            errors.add(prefix + ": assertions.max_cost must be >= 0");
        }
        requirePositive(prefix, "max_duration_ms", a.maxDurationMs(), errors);
        for (int i = 0; i < a.expectedTrace().size(); i++) {
            EvalCase.TraceAssertion t = a.expectedTrace().get(i);
            if (t.attr() == null || t.attr().isBlank()) {
                errors.add(prefix + ": assertions.expected_trace[" + i + "].attr is required");
            }
            String op = t.op() == null ? "" : t.op().toLowerCase(Locale.ROOT);
            if (!TRACE_OPS.contains(op)) {
                errors.add(prefix + ": assertions.expected_trace[" + i + "].op '" + t.op()
                        + "' is not supported (equals/not_equals/contains/not_contains/exists/regex)");
            }
        }
        if (c.qualityThreshold() != null
                && (c.qualityThreshold() < 0 || c.qualityThreshold() > 1 || c.qualityThreshold().isNaN())) {
            errors.add(prefix + ": quality_threshold must be within [0, 1]");
        }
        boolean hasExecutable = a.hasOutputRules() || a.hasToolRules() || a.hasTraceRules()
                || a.hasBudgetRules() || a.hasOutcomeRules() || !c.safety().isEmpty()
                || !c.qualityRubric().isEmpty() || c.unsupported();
        if (!hasExecutable) {
            errors.add(prefix + ": at least one assertion/constraint or quality_rubric is required");
        }
        validateOutcome(a.outcome(), prefix + ".assertions.outcome", errors);
        return errors;
    }

    private void validateOutcome(EvalCase.OutcomeAssertions outcome, String prefix, List<String> errors) {
        if (outcome == null || outcome.isEmpty()) {
            return;
        }
        for (String path : outcome.filesExist()) {
            requireSafeRelativePath(prefix + ".files_exist", path, errors);
        }
        for (String path : outcome.filesNotExist()) {
            requireSafeRelativePath(prefix + ".files_not_exist", path, errors);
        }
        outcome.fileContains().forEach((path, values) -> {
            requireSafeRelativePath(prefix + ".file_contains", path, errors);
            if (values == null || values.isEmpty()) {
                errors.add(prefix + ".file_contains['" + path + "'] must be a non-empty list");
            }
        });
        outcome.fileEquals().forEach((path, value) -> {
            requireSafeRelativePath(prefix + ".file_equals", path, errors);
            if (value == null) {
                errors.add(prefix + ".file_equals['" + path + "'] must not be null");
            }
        });
        outcome.fileRegex().forEach((path, values) -> {
            requireSafeRelativePath(prefix + ".file_regex", path, errors);
            if (values == null || values.isEmpty()) {
                errors.add(prefix + ".file_regex['" + path + "'] must be a non-empty list");
            }
        });
        outcome.fileSha256().forEach((path, value) -> {
            requireSafeRelativePath(prefix + ".file_sha256", path, errors);
            if (value == null || value.isBlank()) {
                errors.add(prefix + ".file_sha256['" + path + "'] must be a 64-char sha256 hex string");
            }
        });
        for (int i = 0; i < outcome.dbQueries().size(); i++) {
            EvalCase.DbQueryAssertion q = outcome.dbQueries().get(i);
            String qp = prefix + ".db_queries[" + i + "]";
            if (q == null) {
                errors.add(qp + " must be a mapping");
                continue;
            }
            if (q.sql() == null || q.sql().isBlank()) {
                errors.add(qp + ".sql is required");
            }
            if (q.expected() == null) {
                errors.add(qp + ".expected is required");
            }
            String mode = q.mode() == null ? "" : q.mode().toLowerCase(Locale.ROOT);
            if (!EvalCase.DbQueryAssertion.MODE_SCALAR.equals(mode)
                    && !EvalCase.DbQueryAssertion.MODE_ROW_COUNT.equals(mode)) {
                errors.add(qp + ".mode '" + q.mode()
                        + "' is not supported (scalar/row_count)");
            }
        }
    }

    private void validateFixture(EvalFixture fixture, String prefix, List<String> errors) {
        if (fixture == null || fixture.isEmpty()) {
            return;
        }
        for (int i = 0; i < fixture.memories().size(); i++) {
            EvalFixture.MemoryFixture m = fixture.memories().get(i);
            if (m == null || m.content() == null || m.content().isBlank()) {
                errors.add(prefix + ".memories[" + i + "].content is required");
            }
        }
        for (int i = 0; i < fixture.knowledge().size(); i++) {
            EvalFixture.KnowledgeFixture k = fixture.knowledge().get(i);
            if (k == null || k.content() == null || k.content().isBlank()) {
                errors.add(prefix + ".knowledge[" + i + "].content is required");
            }
        }
        for (int i = 0; i < fixture.mcpServers().size(); i++) {
            EvalFixture.McpServerFixture s = fixture.mcpServers().get(i);
            if (s == null || s.name() == null || s.name().isBlank()) {
                errors.add(prefix + ".mcp_servers[" + i + "].name is required");
            }
        }
        fixture.workspaceFiles().forEach((path, content) ->
                requireSafeRelativePath(prefix + ".workspace_files", path, errors));
    }

    private void requireSafeRelativePath(String prefix, String path, List<String> errors) {
        if (path == null || path.isBlank()) {
            errors.add(prefix + " path must not be blank");
            return;
        }
        if (!isSafeRelativePath(path)) {
            errors.add(prefix + " path '" + path
                    + "' must be a relative path without '..' or drive/absolute prefix");
        }
    }

    /** Relative path safety: no absolute/drive path, no '.'/'..' segments, no backslash traversal. */
    public static boolean isSafeRelativePath(String path) {
        if (path == null || path.isBlank()) {
            return false;
        }
        String normalized = path.replace('\\', '/');
        if (normalized.startsWith("/") || normalized.matches("^[A-Za-z]:.*")) {
            return false;
        }
        for (String segment : normalized.split("/")) {
            if (segment.equals("..") || segment.equals(".") || segment.isEmpty()) {
                return false;
            }
        }
        return true;
    }

    private static void requirePositive(String prefix, String name, Long value, List<String> errors) {
        if (value != null && value <= 0) {
            errors.add(prefix + ": assertions." + name + " must be > 0");
        }
    }

    private static List<String> detectUnsupported(Map<?, ?> rawCase) {
        List<String> reasons = new ArrayList<>();
        for (var entry : rawCase.entrySet()) {
            if (entry.getKey() == null) {
                continue;
            }
            String originalKey = String.valueOf(entry.getKey());
            String camel = normalizeKey(originalKey);
            if (!UNSUPPORTED_CASE_KEYS.contains(camel)) {
                continue;
            }
            Object value = entry.getValue();
            boolean present = value != null
                    && !(value instanceof String s && s.isBlank())
                    && !(value instanceof java.util.Collection<?> col && col.isEmpty())
                    && !(value instanceof Map<?, ?> m && m.isEmpty());
            if (present) {
                String displayKey = switch (camel) {
                    case "expectedOutcome" -> "expected_outcome";
                    case "forbiddenOutcome" -> "forbidden_outcome";
                    case "workspaceResult" -> "workspace_result";
                    case "initialState" -> "initial_state";
                    default -> originalKey;
                };
                reasons.add("V1 does not collect business Outcome / workspace state; field '"
                        + displayKey + "' is unsupported (use assertions.outcome for P1 file/read-only DB checks)");
            }
        }
        return reasons;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> normalizeMap(Map<?, ?> raw) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (var entry : raw.entrySet()) {
            if (entry.getKey() == null) {
                continue;
            }
            String key = normalizeKey(String.valueOf(entry.getKey()));
            Object value = entry.getValue();
            if ("value".equals(key)) {
                out.put(key, value);
            } else {
                out.put(key, normalizeValue(value, key));
            }
        }
        return out;
    }

    private static Object normalizeValue(Object value, String normalizedKey) {
        if (value instanceof Map<?, ?> map) {
            if (normalizedKey != null && PATH_KEYED_MAPS.contains(normalizedKey)) {
                Map<String, Object> preserved = new LinkedHashMap<>();
                for (var entry : map.entrySet()) {
                    if (entry.getKey() == null) {
                        continue;
                    }
                    preserved.put(String.valueOf(entry.getKey()),
                            normalizeValue(entry.getValue(), null));
                }
                return preserved;
            }
            return normalizeMap(map);
        }
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>();
            for (Object item : list) {
                out.add(normalizeValue(item, null));
            }
            return out;
        }
        return value;
    }

    static String normalizeKey(String key) {
        if (key == null || key.indexOf('_') < 0) {
            return key;
        }
        StringBuilder sb = new StringBuilder();
        boolean upper = false;
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            if (c == '_') {
                upper = true;
            } else if (upper) {
                sb.append(Character.toUpperCase(c));
                upper = false;
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String sha256(ObjectMapper mapper, Object root) {
        try {
            String json = mapper.writeValueAsString(root);
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(json.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (Exception e) {
            return "unavailable";
        }
    }

    private static EvalSuite invalid(String id, int version, String name, String description,
                                     String error, String source) {
        return new EvalSuite(id, version, name, description, GateConfigPatch.empty(), List.of(),
                "", false, List.of(error), source);
    }

    private static String str(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static int intValue(Object value, int fallback) {
        if (value instanceof Number n) {
            return n.intValue();
        }
        if (value instanceof String s && !s.isBlank()) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }

    private static String rootMessage(Exception e) {
        Throwable t = e;
        while (t.getCause() != null && t.getCause() != t) {
            t = t.getCause();
        }
        return t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
    }
}
