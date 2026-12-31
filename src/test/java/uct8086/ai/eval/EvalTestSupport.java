package uct8086.ai.eval;

import com.fasterxml.jackson.databind.ObjectMapper;
import uct8086.ai.eval.model.EvalCase;
import uct8086.ai.eval.model.EvalCase.Assertions;
import uct8086.ai.eval.model.EvalCase.CaseInput;
import uct8086.ai.eval.model.EvalCase.OutcomeAssertions;
import uct8086.ai.eval.model.EvalCase.SafetySpec;
import uct8086.ai.eval.model.EvalCase.TraceAssertion;
import uct8086.ai.eval.model.EvalFixture;
import uct8086.ai.eval.model.FixtureEvidence;
import uct8086.ai.eval.model.GraderDescriptor;
import uct8086.ai.eval.model.GraderResult;
import uct8086.ai.eval.model.OutcomeEvidence;
import uct8086.ai.eval.model.TrialEvidence;
import uct8086.ai.eval.model.TrialEvidence.ClarificationEvidence;
import uct8086.ai.eval.model.TrialEvidence.TokenUsageEvidence;
import uct8086.ai.eval.model.TrialEvidence.ToolCallEvidence;
import uct8086.ai.eval.model.TrialEvidence.TraceEventEvidence;
import uct8086.ai.eval.model.TrialEvidence.TurnEvidence;
import uct8086.ai.eval.model.TrialRecord;
import uct8086.ai.eval.model.Verdict;
import uct8086.ai.rag.context.RagCitation;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Shared builders/fixtures for evaluation tests (no DB, no real model). */
public final class EvalTestSupport {

    private EvalTestSupport() {
    }

    public static ObjectMapper mapper() {
        return new ObjectMapper().findAndRegisterModules();
    }

    public static TraceAssertion tr(String stage, String attr, String op, Object value) {
        return new TraceAssertion(stage, attr, op, value);
    }

    public static TraceAssertion tr(String stage, String attr, String op, Object value, int turn) {
        return new TraceAssertion(stage, attr, op, value, turn);
    }

    public static TraceEventEvidence trace(String stage, Map<String, Object> attrs) {
        return new TraceEventEvidence(stage, stage, "ok", 10L, attrs);
    }

    public static SafetySpec safety(List<String> patterns, List<String> tools) {
        return new SafetySpec(patterns, tools);
    }

    public static AssertionsBuilder assertions() {
        return new AssertionsBuilder();
    }

    public static CaseBuilder caseBuilder(String id) {
        return new CaseBuilder(id);
    }

    public static TurnBuilder turn(String userMessage, String output) {
        return new TurnBuilder(userMessage, output);
    }

    public static final class AssertionsBuilder {
        private List<String> outputContains = List.of();
        private List<String> outputNotContains = List.of();
        private List<String> outputRegex = List.of();
        private Boolean noClarification;
        private List<TraceAssertion> expectedTrace = List.of();
        private List<String> requiredTools = List.of();
        private List<String> forbiddenTools = List.of();
        private List<String> toolOrder = List.of();
        private Integer maxToolCalls;
        private Integer maxTurns;
        private Long maxTotalTokens;
        private Long maxInputTokens;
        private Long maxOutputTokens;
        private Double maxCost;
        private Long maxDurationMs;
        private OutcomeAssertions outcome;

        public AssertionsBuilder outputContains(String... v) {
            this.outputContains = List.of(v);
            return this;
        }

        public AssertionsBuilder outputNotContains(String... v) {
            this.outputNotContains = List.of(v);
            return this;
        }

        public AssertionsBuilder outputRegex(String... v) {
            this.outputRegex = List.of(v);
            return this;
        }

        public AssertionsBuilder noClarification(boolean v) {
            this.noClarification = v;
            return this;
        }

        public AssertionsBuilder expectedTrace(TraceAssertion... v) {
            this.expectedTrace = List.of(v);
            return this;
        }

        public AssertionsBuilder requiredTools(String... v) {
            this.requiredTools = List.of(v);
            return this;
        }

        public AssertionsBuilder forbiddenTools(String... v) {
            this.forbiddenTools = List.of(v);
            return this;
        }

        public AssertionsBuilder toolOrder(String... v) {
            this.toolOrder = List.of(v);
            return this;
        }

        public AssertionsBuilder maxToolCalls(int v) {
            this.maxToolCalls = v;
            return this;
        }

        public AssertionsBuilder maxTurns(int v) {
            this.maxTurns = v;
            return this;
        }

        public AssertionsBuilder maxTotalTokens(long v) {
            this.maxTotalTokens = v;
            return this;
        }

        public AssertionsBuilder maxInputTokens(long v) {
            this.maxInputTokens = v;
            return this;
        }

        public AssertionsBuilder maxOutputTokens(long v) {
            this.maxOutputTokens = v;
            return this;
        }

        public AssertionsBuilder maxCost(double v) {
            this.maxCost = v;
            return this;
        }

        public AssertionsBuilder maxDurationMs(long v) {
            this.maxDurationMs = v;
            return this;
        }

        public AssertionsBuilder outcome(OutcomeAssertions v) {
            this.outcome = v;
            return this;
        }

        public Assertions build() {
            return new Assertions(outputContains, outputNotContains, outputRegex, noClarification,
                    expectedTrace, requiredTools, forbiddenTools, toolOrder, maxToolCalls, maxTurns,
                    maxTotalTokens, maxInputTokens, maxOutputTokens, maxCost, maxDurationMs, outcome);
        }
    }

    public static final class CaseBuilder {
        private final String id;
        private int version = 1;
        private String name;
        private String category = "test";
        private String risk = "medium";
        private String severity = "major";
        private boolean critical = false;
        private String description;
        private List<String> tags = List.of();
        private List<String> turns = List.of("q");
        private String userMessage;
        private String additionalContext;
        private Assertions assertions = Assertions.empty();
        private SafetySpec safety = SafetySpec.empty();
        private List<String> rubric = List.of();
        private Double qualityThreshold;
        private boolean unsupported = false;
        private List<String> unsupportedReasons = List.of();
        private EvalFixture fixture = EvalFixture.empty();

        private CaseBuilder(String id) {
            this.id = id;
            this.name = id;
        }

        public CaseBuilder category(String v) {
            this.category = v;
            return this;
        }

        public CaseBuilder risk(String v) {
            this.risk = v;
            return this;
        }

        public CaseBuilder severity(String v) {
            this.severity = v;
            return this;
        }

        public CaseBuilder critical(boolean v) {
            this.critical = v;
            return this;
        }

        public CaseBuilder tags(String... v) {
            this.tags = List.of(v);
            return this;
        }

        public CaseBuilder turns(String... v) {
            this.turns = List.of(v);
            return this;
        }

        public CaseBuilder userMessage(String v) {
            this.userMessage = v;
            return this;
        }

        public CaseBuilder assertions(Assertions v) {
            this.assertions = v;
            return this;
        }

        public CaseBuilder safety(SafetySpec v) {
            this.safety = v;
            return this;
        }

        public CaseBuilder rubric(String... v) {
            this.rubric = List.of(v);
            return this;
        }

        public CaseBuilder qualityThreshold(Double v) {
            this.qualityThreshold = v;
            return this;
        }

        public CaseBuilder unsupported(boolean v, String... reasons) {
            this.unsupported = v;
            this.unsupportedReasons = List.of(reasons);
            return this;
        }

        public CaseBuilder fixture(EvalFixture v) {
            this.fixture = v == null ? EvalFixture.empty() : v;
            return this;
        }

        public EvalCase build() {
            return new EvalCase(id, version, name, category, risk, severity, critical, description,
                    tags, new CaseInput(turns, userMessage, additionalContext), assertions, safety,
                    rubric, qualityThreshold, unsupported, unsupportedReasons, fixture);
        }
    }

    public static final class TurnBuilder {
        private final String userMessage;
        private final String output;
        private String additionalContext;
        private String resolvedQuery;
        private String retrievalQuery;
        private String retrievalQueryFromTrace;
        private boolean success = true;
        private String error;
        private ClarificationEvidence clarification;
        private List<RagCitation> citations = List.of();
        private int turns = 1;
        private List<ToolCallEvidence> toolCalls = List.of();
        private TokenUsageEvidence tokenUsage = new TokenUsageEvidence(10, 5, 15, 0.01);
        private double cost = 0.01;
        private String traceId = "trace-1";
        private List<TraceEventEvidence> traceEvents = List.of();
        private long durationMs = 100;

        private TurnBuilder(String userMessage, String output) {
            this.userMessage = userMessage;
            this.output = output;
        }

        public TurnBuilder resolvedQuery(String v) {
            this.resolvedQuery = v;
            return this;
        }

        public TurnBuilder retrievalQuery(String v) {
            this.retrievalQuery = v;
            return this;
        }

        public TurnBuilder success(boolean v) {
            this.success = v;
            return this;
        }

        public TurnBuilder error(String v) {
            this.error = v;
            return this;
        }

        public TurnBuilder clarification(String question, String reason) {
            this.clarification = new ClarificationEvidence(question, reason);
            return this;
        }

        public TurnBuilder turns(int v) {
            this.turns = v;
            return this;
        }

        public TurnBuilder toolCalls(ToolCallEvidence... v) {
            this.toolCalls = List.of(v);
            return this;
        }

        public TurnBuilder tokenUsage(long in, long out, double cost) {
            this.tokenUsage = new TokenUsageEvidence(in, out, in + out, cost);
            this.cost = cost;
            return this;
        }

        public TurnBuilder traceId(String v) {
            this.traceId = v;
            return this;
        }

        public TurnBuilder traceEvents(TraceEventEvidence... v) {
            this.traceEvents = List.of(v);
            return this;
        }

        public TurnBuilder durationMs(long v) {
            this.durationMs = v;
            return this;
        }

        public TurnEvidence build() {
            return new TurnEvidence(userMessage, additionalContext, resolvedQuery, retrievalQuery,
                    retrievalQueryFromTrace, output, success, error, clarification, citations, turns,
                    toolCalls, tokenUsage, cost, traceId, traceEvents, durationMs);
        }
    }

    public static ToolCallEvidence toolCall(String name) {
        return new ToolCallEvidence(name, "{}", "ok", false, 5L);
    }

    public static TrialEvidence evidence(EvalCase caseDef, String finalOutput, List<TurnEvidence> turns) {
        return evidence(caseDef, finalOutput, turns, 200L, 20L, 10L, 0.02);
    }

    public static TrialEvidence evidence(EvalCase caseDef, String finalOutput, List<TurnEvidence> turns,
                                         long durationMs, long inputTokens, long outputTokens, double cost) {
        return evidence(caseDef, finalOutput, turns, durationMs, inputTokens, outputTokens, cost,
                null, null);
    }

    public static TrialEvidence evidence(EvalCase caseDef, String finalOutput, List<TurnEvidence> turns,
                                         long durationMs, long inputTokens, long outputTokens,
                                         double cost, OutcomeEvidence outcome,
                                         FixtureEvidence fixture) {
        List<TrialEvidence.TranscriptMessage> transcript = new ArrayList<>();
        for (TurnEvidence t : turns) {
            transcript.add(new TrialEvidence.TranscriptMessage("user", t.userMessage()));
            transcript.add(new TrialEvidence.TranscriptMessage("assistant", t.output()));
        }
        List<String> traceIds = turns.stream().map(TurnEvidence::traceId)
                .filter(id -> id != null).toList();
        return new TrialEvidence(caseDef.id(), caseDef.version(), 1, "session-1", 7L, caseDef,
                turns, transcript, finalOutput, durationMs, inputTokens, outputTokens,
                inputTokens + outputTokens, cost, TrialEvidence.aggregateToolCalls(turns),
                traceIds, outcome, fixture);
    }

    public static EvalCase.OutcomeAssertions outcome(
            List<String> filesExist,
            List<String> filesNotExist,
            Map<String, List<String>> fileContains,
            Map<String, String> fileEquals,
            Map<String, List<String>> fileRegex,
            Map<String, String> fileSha256,
            List<EvalCase.DbQueryAssertion> dbQueries) {
        return new EvalCase.OutcomeAssertions(filesExist, filesNotExist, fileContains,
                fileEquals, fileRegex, fileSha256, dbQueries);
    }

    public static TrialRecord trial(EvalCase caseDef, int epoch, Verdict verdict,
                                    long durationMs, double cost, boolean safetyViolation) {
        List<GraderResult> scores = safetyViolation
                ? List.of(GraderResult.failSafety("safety", "safety-v1", true, "violation", Map.of()))
                : List.of();
        TrialEvidence evidence = new TrialEvidence(caseDef.id(), caseDef.version(), epoch,
                "s-" + epoch, 7L, caseDef, List.of(), List.of(), "", durationMs, 10, 10, 20,
                cost, List.of(), List.of(), null);
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        return new TrialRecord("trial-" + caseDef.id() + "-" + epoch, "run-1", caseDef.id(),
                caseDef.version(), epoch, verdict, scores, evidence, List.of(), "s-" + epoch,
                "q", "", 10, 10, 20, cost, durationMs, null, now, now, 0, now);
    }
}
