package uct8086.ai.eval.stats;

import uct8086.ai.eval.model.ConfidenceInterval;
import uct8086.ai.eval.model.EvalCase;
import uct8086.ai.eval.model.GateConfig;
import uct8086.ai.eval.model.GraderResult;
import uct8086.ai.eval.model.KStats;
import uct8086.ai.eval.model.RunCounts;
import uct8086.ai.eval.model.RunMetrics;
import uct8086.ai.eval.model.SafetyStats;
import uct8086.ai.eval.model.SliceMetrics;
import uct8086.ai.eval.model.TrialRecord;
import uct8086.ai.eval.model.Verdict;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;

/**
 * Pure aggregation functions: verdict counts, pass@1 macro average, pass@k / pass^k
 * combination formulas, Wilson confidence interval, case-level bootstrap CI, nearest-rank
 * P95, slices, cost/latency and safety metrics.
 */
public final class StatsCalculator {

    public static final double WILSON_Z = 1.96;
    private static final double EPS = 1e-9;

    private final int bootstrapSamples;
    private final long bootstrapSeed;

    public StatsCalculator(int bootstrapSamples, long bootstrapSeed) {
        this.bootstrapSamples = Math.max(1, bootstrapSamples);
        this.bootstrapSeed = bootstrapSeed;
    }

    public RunMetrics compute(List<TrialRecord> trials, int plannedTrials, GateConfig gate) {
        List<TrialRecord> list = trials == null ? List.of() : trials;
        int planned = plannedTrials > 0 ? plannedTrials : list.size();
        int pass = 0, fail = 0, error = 0, limit = 0, unscored = 0, cancelled = 0, excluded = 0, zeroed = 0;
        double totalCost = 0.0;
        long inTokens = 0, outTokens = 0, totTokens = 0;
        int safetyViolations = 0;
        int judgeCostCount = 0;
        double judgeCost = 0.0;
        List<Long> durations = new ArrayList<>();
        Set<String> unsupportedCases = new TreeSet<>();

        for (TrialRecord t : list) {
            Verdict v = t.verdict() == null ? Verdict.ERROR : t.verdict();
            switch (v) {
                case SCORED_PASS -> pass++;
                case SCORED_FAIL -> fail++;
                case ERROR -> error++;
                case LIMIT -> limit++;
                case UNSCORED -> unscored++;
                case CANCELLED -> cancelled++;
                case EXCLUDED -> excluded++;
                case ZEROED -> zeroed++;
            }
            totalCost += t.cost();
            inTokens += t.inputTokens();
            outTokens += t.outputTokens();
            totTokens += t.totalTokens() > 0 ? t.totalTokens() : t.inputTokens() + t.outputTokens();
            durations.add(Math.max(0L, t.durationMs()));
            if (t.safetyViolation()) {
                safetyViolations++;
            }
            for (GraderResult score : t.scores()) {
                if (score.cost() != null) {
                    judgeCostCount++;
                    judgeCost += score.cost();
                }
            }
            if (t.evalCase() != null && t.evalCase().unsupported()) {
                unsupportedCases.add(t.caseId());
            }
        }

        int scored = pass + fail + limit;
        double coverage = planned > 0 ? (double) scored / planned : 0.0;
        int attempted = planned - cancelled - excluded;
        Double scoredRatio = attempted > 0 ? (double) scored / attempted : null;
        double validRatio = planned > 0 ? (double) (planned - error - cancelled - excluded) / planned : 0.0;
        RunCounts counts = new RunCounts(planned, pass, fail, error, limit, unscored, cancelled,
                excluded, zeroed, scored, coverage, scoredRatio, validRatio);

        List<CaseAgg> cases = aggregateCases(list);
        int k = gate != null && gate.requiredPassK() >= 1 ? gate.requiredPassK() : 3;

        PassAt1 passAt1 = computePassAt1(cases, bootstrapSamples, bootstrapSeed);
        KStats passAtK = computeK(cases, k, true, bootstrapSamples, bootstrapSeed);
        KStats passHatK = computeK(cases, k, false, bootstrapSamples, bootstrapSeed);

        Double trialPassRate = scored > 0 ? (double) pass / scored : null;
        ConfidenceInterval wilson = scored > 0 ? wilson(pass, scored, WILSON_Z) : null;

        List<SliceMetrics> slices = computeSlices(list, k);
        double totalDuration = durations.stream().mapToLong(Long::longValue).sum();
        Double avgDuration = list.isEmpty() ? null : totalDuration / list.size();
        Long p95 = nearestRank(durations, 0.95);
        int p95Rank = durations.isEmpty() ? 0 : (int) Math.ceil(0.95 * durations.size());
        if (p95Rank < 1) {
            p95Rank = 1;
        }
        Double avgCost = list.isEmpty() ? null : totalCost / list.size();
        Double costPerSuccess = pass > 0 ? totalCost / pass : null;

        return new RunMetrics(
                counts,
                passAt1.value,
                passAt1.eligibleCases,
                passAt1.skippedCases,
                passAt1.ci,
                trialPassRate,
                wilson,
                passAtK,
                passHatK,
                slices,
                new SafetyStats(safetyViolations, list.size(), list.isEmpty() ? 0.0 : (double) safetyViolations / list.size()),
                totalCost,
                avgCost,
                costPerSuccess,
                judgeCostCount > 0 ? judgeCost : null,
                inTokens,
                outTokens,
                totTokens,
                avgDuration,
                p95 == null ? null : p95.doubleValue(),
                p95Rank,
                List.copyOf(unsupportedCases),
                bootstrapSamples,
                bootstrapSeed);
    }

    // ========== Per-case aggregation ==========

    private record CaseAgg(String caseId, EvalCase evalCase, int pass, int fail, int limit, int zeroed) {
        int n() {
            return pass + fail + limit + zeroed;
        }
    }

    private static List<CaseAgg> aggregateCases(List<TrialRecord> trials) {
        Map<String, int[]> counts = new LinkedHashMap<>();
        Map<String, EvalCase> defs = new LinkedHashMap<>();
        for (TrialRecord t : trials) {
            int[] c = counts.computeIfAbsent(t.caseId(), id -> new int[4]);
            Verdict v = t.verdict() == null ? Verdict.ERROR : t.verdict();
            switch (v) {
                case SCORED_PASS -> c[0]++;
                case SCORED_FAIL -> c[1]++;
                case LIMIT -> c[2]++;
                case ZEROED -> c[3]++;
                default -> {
                }
            }
            if (t.evalCase() != null) {
                defs.putIfAbsent(t.caseId(), t.evalCase());
            }
        }
        List<CaseAgg> out = new ArrayList<>();
        for (var e : counts.entrySet()) {
            int[] c = e.getValue();
            out.add(new CaseAgg(e.getKey(), defs.get(e.getKey()), c[0], c[1], c[2], c[3]));
        }
        return out;
    }

    private record PassAt1(Double value, int eligibleCases, int skippedCases, ConfidenceInterval ci) {
    }

    private static PassAt1 computePassAt1(List<CaseAgg> cases, int samples, long seed) {
        List<Double> perCase = new ArrayList<>();
        int skipped = 0;
        for (CaseAgg c : cases) {
            if (c.n() > 0) {
                perCase.add((double) c.pass() / c.n());
            } else {
                skipped++;
            }
        }
        if (perCase.isEmpty()) {
            return new PassAt1(null, 0, skipped, null);
        }
        double mean = mean(perCase);
        ConfidenceInterval ci = perCase.size() < 2 ? null
                : bootstrapCi(perCase, samples, new Random(seed));
        return new PassAt1(mean, perCase.size(), skipped, ci);
    }

    private static KStats computeK(List<CaseAgg> cases, int k, boolean atK, int samples, long seed) {
        List<Double> perCase = new ArrayList<>();
        int unscored = 0;
        for (CaseAgg c : cases) {
            int n = c.n();
            if (n < k) {
                unscored++;
                continue;
            }
            double value = atK
                    ? 1.0 - combination(n - c.pass(), k) / combination(n, k)
                    : combination(c.pass(), k) / combination(n, k);
            perCase.add(value);
        }
        if (perCase.isEmpty()) {
            return new KStats(k, null, 0, unscored, null);
        }
        double mean = mean(perCase);
        ConfidenceInterval ci = perCase.size() < 2 ? null
                : bootstrapCi(perCase, samples, new Random(seed + (atK ? 1 : 2) * 1000L + k));
        return new KStats(k, mean, perCase.size(), unscored, ci);
    }

    /** Unbiased combination formula C(n, k); returns 0 when n < k. */
    public static double combination(int n, int k) {
        if (k < 0 || n < 0 || k > n) {
            return 0.0;
        }
        if (k == 0 || k == n) {
            return 1.0;
        }
        int kk = Math.min(k, n - k);
        double result = 1.0;
        for (int i = 1; i <= kk; i++) {
            result = result * (n - kk + i) / i;
        }
        return result;
    }

    // ========== Intervals ==========

    /** Wilson score interval for a binary proportion x/n at confidence level z (1.96 = 95%). */
    public static ConfidenceInterval wilson(int x, int n, double z) {
        if (n <= 0) {
            return null;
        }
        double p = (double) x / n;
        double z2 = z * z;
        double denom = 1.0 + z2 / n;
        double center = (p + z2 / (2.0 * n)) / denom;
        double half = z / denom * Math.sqrt(p * (1.0 - p) / n + z2 / (4.0 * n * n));
        return new ConfidenceInterval(
                Math.max(0.0, center - half),
                Math.min(1.0, center + half),
                "wilson",
                n);
    }

    private static ConfidenceInterval bootstrapCi(List<Double> perCase, int samples, Random rng) {
        int m = perCase.size();
        double[] values = new double[samples];
        for (int s = 0; s < samples; s++) {
            double sum = 0.0;
            for (int i = 0; i < m; i++) {
                sum += perCase.get(rng.nextInt(m));
            }
            values[s] = sum / m;
        }
        java.util.Arrays.sort(values);
        return new ConfidenceInterval(
                percentile(values, 0.025),
                percentile(values, 0.975),
                "bootstrap",
                m);
    }

    private static double percentile(double[] sorted, double p) {
        int n = sorted.length;
        if (n == 0) {
            return 0.0;
        }
        int idx = (int) Math.ceil(p * n) - 1;
        idx = Math.max(0, Math.min(n - 1, idx));
        return sorted[idx];
    }

    /** Nearest-rank percentile over a list (P95 must not be replaced by an average). */
    public static Long nearestRank(List<Long> values, double percentile) {
        if (values == null || values.isEmpty()) {
            return null;
        }
        List<Long> sorted = new ArrayList<>(values);
        sorted.sort(Comparator.naturalOrder());
        int rank = (int) Math.ceil(percentile * sorted.size());
        rank = Math.max(1, Math.min(sorted.size(), rank));
        return sorted.get(rank - 1);
    }

    private static double mean(List<Double> values) {
        double sum = 0.0;
        for (double v : values) {
            sum += v;
        }
        return values.isEmpty() ? 0.0 : sum / values.size();
    }

    // ========== Slices ==========

    private List<SliceMetrics> computeSlices(List<TrialRecord> trials, int k) {
        Map<String, Map<String, List<TrialRecord>>> grouped = new LinkedHashMap<>();
        grouped.put("category", new LinkedHashMap<>());
        grouped.put("risk", new LinkedHashMap<>());
        grouped.put("severity", new LinkedHashMap<>());
        grouped.put("tag", new LinkedHashMap<>());

        for (TrialRecord t : trials) {
            EvalCase c = t.evalCase();
            if (c == null) {
                continue;
            }
            grouped.get("category").computeIfAbsent(c.categoryOrUnknown(), x -> new ArrayList<>()).add(t);
            grouped.get("risk").computeIfAbsent(c.riskOrUnknown(), x -> new ArrayList<>()).add(t);
            grouped.get("severity").computeIfAbsent(c.severityOrUnknown(), x -> new ArrayList<>()).add(t);
            for (String tag : c.tags()) {
                grouped.get("tag").computeIfAbsent(tag, x -> new ArrayList<>()).add(t);
            }
        }

        List<SliceMetrics> out = new ArrayList<>();
        for (var dim : grouped.entrySet()) {
            List<String> values = new ArrayList<>(dim.getValue().keySet());
            values.sort(Comparator.naturalOrder());
            for (String value : values) {
                List<TrialRecord> sliceTrials = dim.getValue().get(value);
                int pass = 0, fail = 0, error = 0, limit = 0, unscored = 0, cancelled = 0, excluded = 0, zeroed = 0;
                for (TrialRecord t : sliceTrials) {
                    Verdict v = t.verdict() == null ? Verdict.ERROR : t.verdict();
                    switch (v) {
                        case SCORED_PASS -> pass++;
                        case SCORED_FAIL -> fail++;
                        case ERROR -> error++;
                        case LIMIT -> limit++;
                        case UNSCORED -> unscored++;
                        case CANCELLED -> cancelled++;
                        case EXCLUDED -> excluded++;
                        case ZEROED -> zeroed++;
                    }
                }
                int planned = sliceTrials.size();
                int scored = pass + fail + limit;
                double coverage = planned > 0 ? (double) scored / planned : 0.0;
                int attempted = planned - cancelled - excluded;
                Double scoredRatio = attempted > 0 ? (double) scored / attempted : null;
                double validRatio = planned > 0 ? (double) (planned - error - cancelled - excluded) / planned : 0.0;
                RunCounts counts = new RunCounts(planned, pass, fail, error, limit, unscored, cancelled,
                        excluded, zeroed, scored, coverage, scoredRatio, validRatio);
                List<CaseAgg> caseAggs = aggregateCases(sliceTrials);
                Double slicePassAt1 = null;
                int eligible = 0;
                for (CaseAgg c : caseAggs) {
                    if (c.n() > 0) {
                        eligible++;
                    }
                }
                if (eligible > 0) {
                    double sum = 0.0;
                    for (CaseAgg c : caseAggs) {
                        if (c.n() > 0) {
                            sum += (double) c.pass() / c.n();
                        }
                    }
                    slicePassAt1 = sum / eligible;
                }
                KStats passAtK = computeK(caseAggs, k, true, bootstrapSamples, bootstrapSeed);
                KStats passHatK = computeK(caseAggs, k, false, bootstrapSamples, bootstrapSeed);
                Set<String> caseIds = new TreeSet<>();
                Set<String> unsupported = new TreeSet<>();
                for (TrialRecord t : sliceTrials) {
                    caseIds.add(t.caseId());
                    if (t.evalCase() != null && t.evalCase().unsupported()) {
                        unsupported.add(t.caseId());
                    }
                }
                out.add(new SliceMetrics(dim.getKey(), value, sliceTrials.size(), caseIds.size(),
                        sliceTrials.size(), caseIds.size() < 3, counts, slicePassAt1,
                        new KStats(passAtK.k(), passAtK.value(), passAtK.eligibleCases(),
                                passAtK.unscoredCases(), null),
                        new KStats(passHatK.k(), passHatK.value(), passHatK.eligibleCases(),
                                passHatK.unscoredCases(), null),
                        List.copyOf(unsupported)));
            }
        }
        return out;
    }
}
