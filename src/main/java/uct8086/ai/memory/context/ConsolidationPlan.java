package uct8086.ai.memory.context;

import java.util.List;

/**
 * Parsed memory-consolidation plan returned by the LLM: an ordered list of operations on
 * existing/new memories plus an optional aggregated {@code profileSummary}.
 *
 * <p>Legacy LLM array output ({@code [{category, content, kind, importance}]}) is converted
 * to {@code ADD} operations for backwards compatibility.
 */
public record ConsolidationPlan(List<MemoryOperation> operations, ProfileSummary profileSummary) {

    public static final String OP_ADD = "ADD";
    public static final String OP_UPDATE = "UPDATE";
    public static final String OP_MERGE = "MERGE";
    public static final String OP_SUPERSEDE = "SUPERSEDE";
    public static final String OP_SKIP = "SKIP";

    public ConsolidationPlan {
        operations = operations == null ? List.of() : List.copyOf(operations);
    }

    public static ConsolidationPlan empty() {
        return new ConsolidationPlan(List.of(), null);
    }

    public boolean isEmpty() {
        return operations.isEmpty() && profileSummary == null;
    }

    /**
     * One operation. {@code op} is one of ADD/UPDATE/MERGE/SUPERSEDE/SKIP.
     * {@code targetId}/{@code targetIds} reference ids from the existing-memory context only.
     */
    public record MemoryOperation(
            String op,
            String targetId,
            List<String> targetIds,
            String category,
            String content,
            String kind,
            Integer importance,
            String reason
    ) {
        public MemoryOperation {
            targetIds = targetIds == null ? List.of() : List.copyOf(targetIds);
        }

        public boolean is(String expected) {
            return expected != null && expected.equalsIgnoreCase(op);
        }
    }

    /**
     * Aggregated profile summary proposed by the LLM.
     */
    public record ProfileSummary(
            String content,
            Integer importance,
            List<String> sourceMemoryIds,
            String reason
    ) {
        public ProfileSummary {
            sourceMemoryIds = sourceMemoryIds == null ? List.of() : List.copyOf(sourceMemoryIds);
        }
    }
}
