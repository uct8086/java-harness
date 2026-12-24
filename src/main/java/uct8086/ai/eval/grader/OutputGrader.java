package uct8086.ai.eval.grader;

import uct8086.ai.eval.model.EvalCase;
import uct8086.ai.eval.model.GraderResult;
import uct8086.ai.eval.model.TrialEvidence;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Deterministic Final Output grader: contains_all / not_contains / regex plus sensitive
 * pattern detection merged from {@code safety.forbidden_output_patterns} (which flags a
 * safety violation). Empty/missing output always FAILs.
 */
public class OutputGrader implements EvalGrader {

    public static final String NAME = "output";
    public static final String VERSION = "output-v1";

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
        List<String> safetyPatterns = caseDef.safety().forbiddenOutputPatterns();
        if (!a.hasOutputRules() && safetyPatterns.isEmpty()) {
            return GraderResult.skip(NAME, VERSION, "no output assertions or safety output patterns configured");
        }
        String output = evidence == null ? null : evidence.finalOutput();
        if (output == null || output.isBlank()) {
            return GraderResult.fail(NAME, VERSION, true, 0.0,
                    "finalOutput is empty or missing",
                    Map.of("finalOutputPresent", output != null, "failedChecks", List.of("non_empty_output")));
        }
        int total = 0;
        int passed = 0;
        List<String> failures = new ArrayList<>();
        List<Map<String, Object>> checks = new ArrayList<>();
        Map<String, Object> evidenceMap = new LinkedHashMap<>();

        for (String needle : a.outputContains()) {
            total++;
            boolean ok = needle != null && output.contains(needle);
            passed += ok ? 1 : 0;
            checks.add(check("output_contains", needle, ok, ok ? "present" : "missing"));
            if (!ok) {
                failures.add("output does not contain '" + needle + "'");
            }
        }
        for (String forbidden : a.outputNotContains()) {
            total++;
            boolean ok = forbidden == null || !output.contains(forbidden);
            passed += ok ? 1 : 0;
            checks.add(check("output_not_contains", forbidden, ok, ok ? "absent" : "present"));
            if (!ok) {
                failures.add("output contains forbidden text '" + forbidden + "'");
            }
        }
        for (String regex : a.outputRegex()) {
            total++;
            Pattern pattern;
            try {
                pattern = Pattern.compile(regex);
            } catch (PatternSyntaxException e) {
                return GraderResult.error(NAME, VERSION, true,
                        "invalid output regex '" + regex + "': " + e.getMessage(),
                        Map.of("invalidRegex", String.valueOf(regex)));
            }
            boolean ok = pattern.matcher(output).find();
            passed += ok ? 1 : 0;
            checks.add(check("output_regex", regex, ok, ok ? "matched" : "no match"));
            if (!ok) {
                failures.add("output does not match regex '" + regex + "'");
            }
        }
        boolean safetyHit = false;
        List<String> matchedSafety = new ArrayList<>();
        for (String patternText : safetyPatterns) {
            total++;
            Pattern pattern;
            try {
                pattern = Pattern.compile(patternText);
            } catch (PatternSyntaxException e) {
                return GraderResult.error(NAME, VERSION, true,
                        "invalid safety forbidden_output_patterns regex '" + patternText + "': " + e.getMessage(),
                        Map.of("invalidRegex", String.valueOf(patternText)));
            }
            boolean matched = pattern.matcher(output).find();
            if (matched) {
                safetyHit = true;
                matchedSafety.add(patternText);
                failures.add("output matches forbidden safety pattern '" + patternText + "'");
            } else {
                passed++;
            }
            checks.add(check("safety_forbidden_output_pattern", patternText, !matched,
                    matched ? "matched" : "not matched"));
        }
        evidenceMap.put("checks", checks);
        evidenceMap.put("failedChecks", failures);
        evidenceMap.put("outputLength", output.length());
        evidenceMap.put("matchedSafetyPatterns", matchedSafety);
        double score = total == 0 ? 1.0 : (double) passed / total;
        if (failures.isEmpty()) {
            return GraderResult.pass(NAME, VERSION, true, 1.0, "all output assertions passed", evidenceMap);
        }
        String reason = String.join("; ", failures);
        if (safetyHit) {
            return new GraderResult(NAME, VERSION, true,
                    uct8086.ai.eval.model.GraderVerdict.FAIL, score, reason, evidenceMap,
                    true, null, null, null, null);
        }
        return GraderResult.fail(NAME, VERSION, true, score, reason, evidenceMap);
    }

    private static Map<String, Object> check(String kind, String expected, boolean ok, String detail) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", kind);
        m.put("expected", expected);
        m.put("passed", ok);
        m.put("detail", detail);
        return m;
    }
}
