package uct8086.ai.eval.grader;

import uct8086.ai.eval.model.EvalCase;
import uct8086.ai.eval.model.GraderResult;
import uct8086.ai.eval.model.TrialEvidence;
import uct8086.ai.eval.model.TrialEvidence.TraceEventEvidence;
import uct8086.ai.eval.model.TrialEvidence.TurnEvidence;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Deterministic trace/trajectory grader.
 *
 * <p>Matches {@code expected_trace} assertions against trace events (stage optional, attr
 * supports dot paths and array {@code contains}), with a fallback to the turn-level
 * {@code resolvedQuery}/{@code retrievalQuery} fields so content assertions still work
 * when trace attributes were stripped by {@code capture-content=false}. When an assertion
 * specifies {@code turn} (0-based) only that turn's events/top-level fields are checked;
 * {@code turn=null} keeps the backwards-compatible any-turn semantics. Missing attributes
 * FAIL with an explicit reason instead of silently passing; a negative or out-of-range
 * {@code turn} also FAILs explicitly. Invalid regex is a grader ERROR.
 */
public class TraceGrader implements EvalGrader {

    public static final String NAME = "trace";
    public static final String VERSION = "trace-v1";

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
        EvalCase.Assertions a = caseDef.assertions();
        boolean checkClarification = Boolean.TRUE.equals(a.noClarification());
        if (a.expectedTrace().isEmpty() && !checkClarification) {
            return GraderResult.skip(NAME, VERSION, "no trace assertions configured");
        }
        // Compile all regex assertions up front so a bad pattern is an ERROR, not a FAIL.
        Map<Integer, Pattern> regexCache = new LinkedHashMap<>();
        for (int i = 0; i < a.expectedTrace().size(); i++) {
            EvalCase.TraceAssertion t = a.expectedTrace().get(i);
            if ("regex".equalsIgnoreCase(t.op())) {
                try {
                    regexCache.put(i, Pattern.compile(String.valueOf(t.value())));
                } catch (PatternSyntaxException e) {
                    return GraderResult.error(NAME, VERSION, true,
                            "invalid regex in expected_trace[" + i + "]: " + e.getMessage(),
                            Map.of("invalidRegex", String.valueOf(t.value()), "assertionIndex", i));
                }
            }
        }
        List<TurnEvidence> turns = evidence == null ? List.of() : evidence.turns();
        int total = 0;
        int passed = 0;
        List<String> failures = new ArrayList<>();
        List<Map<String, Object>> checks = new ArrayList<>();

        for (int i = 0; i < a.expectedTrace().size(); i++) {
            EvalCase.TraceAssertion t = a.expectedTrace().get(i);
            total++;
            AssertionOutcome outcome = evaluateAssertion(t, turns, regexCache.get(i));
            passed += outcome.passed() ? 1 : 0;
            Map<String, Object> check = new LinkedHashMap<>();
            check.put("index", i);
            check.put("stage", t.stage());
            check.put("attr", t.attr());
            check.put("op", t.op());
            check.put("expected", t.value());
            check.put("turn", t.turn());
            check.put("passed", outcome.passed());
            check.put("actual", outcome.actuals());
            check.put("detail", outcome.detail());
            checks.add(check);
            if (!outcome.passed()) {
                failures.add("expected_trace[" + i + "] " + describe(t) + ": " + outcome.detail());
            }
        }
        if (checkClarification) {
            total++;
            List<String> clarifiedTurns = new ArrayList<>();
            if (turns.isEmpty()) {
                failures.add("no turn evidence available to verify no_clarification");
                checks.add(Map.of("type", "no_clarification", "passed", false,
                        "detail", "no turn evidence"));
            } else {
                for (int i = 0; i < turns.size(); i++) {
                    TurnEvidence turn = turns.get(i);
                    if (turn.clarification() != null) {
                        clarifiedTurns.add("turn[" + i + "] question='" + turn.clarification().question()
                                + "' reason='" + turn.clarification().reason() + "'");
                    }
                }
                boolean ok = clarifiedTurns.isEmpty();
                passed += ok ? 1 : 0;
                Map<String, Object> check = new LinkedHashMap<>();
                check.put("type", "no_clarification");
                check.put("passed", ok);
                check.put("detail", ok ? "no turn raised clarification" : "clarification raised");
                check.put("clarifiedTurns", clarifiedTurns);
                checks.add(check);
                if (!ok) {
                    failures.add("clarification must not be raised: " + String.join("; ", clarifiedTurns));
                }
            }
        }
        Map<String, Object> evidenceMap = new LinkedHashMap<>();
        evidenceMap.put("checks", checks);
        evidenceMap.put("failedChecks", failures);
        evidenceMap.put("turnCount", turns.size());
        double score = total == 0 ? 1.0 : (double) passed / total;
        if (failures.isEmpty()) {
            return GraderResult.pass(NAME, VERSION, true, 1.0, "all trace assertions passed", evidenceMap);
        }
        return GraderResult.fail(NAME, VERSION, true, score, String.join("; ", failures), evidenceMap);
    }

    private record AssertionOutcome(boolean passed, List<Object> actuals, String detail) {
    }

    private AssertionOutcome evaluateAssertion(EvalCase.TraceAssertion t, List<TurnEvidence> turns,
                                               Pattern regex) {
        String op = t.op() == null ? "equals" : t.op().toLowerCase(java.util.Locale.ROOT);
        if (t.turn() != null) {
            int turnIndex = t.turn();
            if (turnIndex < 0) {
                return new AssertionOutcome(false, List.of(),
                        "turn index " + turnIndex + " must be >= 0 (0-based turn index)");
            }
            if (turnIndex >= turns.size()) {
                return new AssertionOutcome(false, List.of(),
                        "turn index " + turnIndex + " out of range (turnCount=" + turns.size() + ")");
            }
            List<Object> actuals = new ArrayList<>();
            collectTurnActuals(t, turns.get(turnIndex), actuals);
            return matchActuals(t, op, regex, actuals);
        }
        List<Object> actuals = new ArrayList<>();
        for (TurnEvidence turn : turns) {
            collectTurnActuals(t, turn, actuals);
        }
        return matchActuals(t, op, regex, actuals);
    }

    private void collectTurnActuals(EvalCase.TraceAssertion t, TurnEvidence turn,
                                    List<Object> actuals) {
        if (turn == null) {
            return;
        }
        if (turn.traceEvents() != null) {
            for (TraceEventEvidence event : turn.traceEvents()) {
                if (event == null) {
                    continue;
                }
                if (t.stage() != null && !t.stage().isBlank()
                        && !t.stage().equals(event.stage())) {
                    continue;
                }
                AttrLookup lookup = resolveAttr(event, t.attr());
                if (lookup.found()) {
                    actuals.add(lookup.value());
                }
            }
        }
        // Fallback for content attrs when trace attributes were stripped.
        if ("resolvedQuery".equals(t.attr()) && turn.resolvedQuery() != null) {
            actuals.add(turn.resolvedQuery());
        } else if ("retrievalQuery".equals(t.attr()) && turn.retrievalQuery() != null) {
            actuals.add(turn.retrievalQuery());
        }
    }

    private AssertionOutcome matchActuals(EvalCase.TraceAssertion t, String op, Pattern regex,
                                          List<Object> actuals) {
        if ("exists".equals(op)) {
            boolean wantExists = !isFalseLike(t.value());
            long nonNull = actuals.stream().filter(Objects::nonNull).count();
            boolean ok = wantExists ? nonNull > 0 : actuals.isEmpty();
            return new AssertionOutcome(ok, actuals,
                    ok ? (wantExists ? "attribute exists" : "attribute absent as expected")
                            : (wantExists ? "attribute '" + t.attr() + "' not found in trace events or turn evidence"
                            : "attribute '" + t.attr() + "' unexpectedly present"));
        }
        if (actuals.isEmpty()) {
            return new AssertionOutcome(false, List.of(),
                    "attribute '" + t.attr() + "' missing in " + scopeLabel(t)
                            + " (evidence incomplete; "
                            + "check uct8086.ai.observability.capture-content for query content)");
        }
        boolean anyMatched = false;
        for (Object actual : actuals) {
            if (matches(op, actual, t.value(), regex)) {
                anyMatched = true;
                break;
            }
        }
        return new AssertionOutcome(anyMatched, actuals,
                anyMatched ? "matched (" + op + ")"
                        : "no value matched " + op + " expected=" + t.value() + " actual=" + actuals);
    }

    private static String scopeLabel(EvalCase.TraceAssertion t) {
        return t.turn() == null
                ? "trace events/turn evidence"
                : "turn[" + t.turn() + "] trace events/turn evidence";
    }

    private static boolean matches(String op, Object actual, Object expected, Pattern regex) {
        return switch (op) {
            case "equals" -> looseEquals(actual, expected);
            case "not_equals" -> !looseEquals(actual, expected);
            case "contains" -> looseContains(actual, expected);
            case "not_contains" -> !looseContains(actual, expected);
            case "regex" -> regex != null && actual != null && regex.matcher(String.valueOf(actual)).find();
            default -> false;
        };
    }

    private record AttrLookup(boolean found, Object value) {
    }

    static AttrLookup resolveAttr(TraceEventEvidence event, String attr) {
        if (attr == null || attr.isBlank()) {
            return new AttrLookup(false, null);
        }
        if ("stage".equals(attr)) {
            return event.stage() == null ? new AttrLookup(false, null) : new AttrLookup(true, event.stage());
        }
        if ("name".equals(attr)) {
            return event.name() == null ? new AttrLookup(false, null) : new AttrLookup(true, event.name());
        }
        if ("status".equals(attr)) {
            return event.status() == null ? new AttrLookup(false, null) : new AttrLookup(true, event.status());
        }
        if ("durationMs".equals(attr)) {
            return event.durationMs() == null ? new AttrLookup(false, null) : new AttrLookup(true, event.durationMs());
        }
        String path = attr;
        if (path.startsWith("attributes.")) {
            path = path.substring("attributes.".length());
        }
        Object current = event.attributes();
        for (String segment : path.split("\\.")) {
            if (current instanceof Map<?, ?> map) {
                if (!map.containsKey(segment)) {
                    return new AttrLookup(false, null);
                }
                current = map.get(segment);
            } else if (current instanceof List<?> list) {
                try {
                    int idx = Integer.parseInt(segment);
                    if (idx < 0 || idx >= list.size()) {
                        return new AttrLookup(false, null);
                    }
                    current = list.get(idx);
                } catch (NumberFormatException e) {
                    return new AttrLookup(false, null);
                }
            } else {
                return new AttrLookup(false, null);
            }
        }
        return new AttrLookup(true, current);
    }

    private static boolean looseEquals(Object actual, Object expected) {
        if (actual == null || expected == null) {
            return actual == expected;
        }
        if (actual instanceof Collection<?> actualCol && expected instanceof Collection<?> expectedCol) {
            if (actualCol.size() != expectedCol.size()) {
                return false;
            }
            var ai = actualCol.iterator();
            var ei = expectedCol.iterator();
            while (ai.hasNext() && ei.hasNext()) {
                if (!looseEquals(ai.next(), ei.next())) {
                    return false;
                }
            }
            return true;
        }
        String a = String.valueOf(actual).trim();
        String e = String.valueOf(expected).trim();
        if (a.equals(e)) {
            return true;
        }
        Boolean ab = parseBool(a);
        Boolean eb = parseBool(e);
        if (ab != null && eb != null) {
            return ab.equals(eb);
        }
        BigDecimal an = parseNumber(a);
        BigDecimal en = parseNumber(e);
        if (an != null && en != null) {
            return an.compareTo(en) == 0;
        }
        return false;
    }

    private static boolean looseContains(Object actual, Object expected) {
        if (actual == null || expected == null) {
            return false;
        }
        if (actual instanceof Collection<?> col) {
            for (Object item : col) {
                if (looseEquals(item, expected)) {
                    return true;
                }
                if (item != null && String.valueOf(item).contains(String.valueOf(expected))) {
                    return true;
                }
            }
            return false;
        }
        if (actual instanceof Map<?, ?> map) {
            if (expected instanceof Collection<?> cols) {
                return cols.stream().allMatch(k -> map.containsKey(String.valueOf(k)));
            }
            return map.containsKey(String.valueOf(expected))
                    || String.valueOf(map).contains(String.valueOf(expected));
        }
        return String.valueOf(actual).contains(String.valueOf(expected));
    }

    private static Boolean parseBool(String s) {
        if ("true".equalsIgnoreCase(s)) {
            return Boolean.TRUE;
        }
        if ("false".equalsIgnoreCase(s)) {
            return Boolean.FALSE;
        }
        return null;
    }

    private static BigDecimal parseNumber(String s) {
        try {
            return new BigDecimal(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static boolean isFalseLike(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean b) {
            return !b;
        }
        String s = String.valueOf(value).trim();
        return "false".equalsIgnoreCase(s) || "0".equals(s);
    }

    private static String describe(EvalCase.TraceAssertion t) {
        return "{stage=" + (t.stage() == null ? "*" : t.stage())
                + ", attr=" + t.attr() + ", op=" + t.op()
                + ", turn=" + (t.turn() == null ? "*" : t.turn()) + "}";
    }
}
