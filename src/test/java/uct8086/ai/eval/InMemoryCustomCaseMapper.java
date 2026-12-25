package uct8086.ai.eval;

import uct8086.ai.eval.persistence.EvalCustomCaseEntity;
import uct8086.ai.eval.persistence.EvalCustomCaseMapper;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** In-memory fake of {@link EvalCustomCaseMapper} for DB-free tests. */
public class InMemoryCustomCaseMapper implements EvalCustomCaseMapper {

    private final Map<String, EvalCustomCaseEntity> rows = new LinkedHashMap<>();

    private static String key(String suiteId, String caseId) {
        return suiteId + "\u0000" + caseId;
    }

    @Override
    public synchronized EvalCustomCaseEntity findOne(String suiteId, String caseId) {
        EvalCustomCaseEntity row = rows.get(key(suiteId, caseId));
        return row == null ? null : copy(row);
    }

    @Override
    public synchronized List<EvalCustomCaseEntity> findAllOrdered() {
        return ordered(rows.values());
    }

    @Override
    public synchronized List<EvalCustomCaseEntity> findEnabled() {
        List<EvalCustomCaseEntity> out = new ArrayList<>();
        for (EvalCustomCaseEntity row : ordered(rows.values())) {
            if (!Boolean.FALSE.equals(row.getEnabled())) {
                out.add(copy(row));
            }
        }
        return out;
    }

    @Override
    public synchronized List<EvalCustomCaseEntity> findBySuiteId(String suiteId) {
        List<EvalCustomCaseEntity> out = new ArrayList<>();
        for (EvalCustomCaseEntity row : ordered(rows.values())) {
            if (suiteId != null && suiteId.equals(row.getSuiteId())) {
                out.add(copy(row));
            }
        }
        return out;
    }

    @Override
    public synchronized int insertRow(EvalCustomCaseEntity entity) {
        String key = key(entity.getSuiteId(), entity.getCaseId());
        if (rows.containsKey(key)) {
            throw new IllegalStateException("duplicate custom case key " + key);
        }
        rows.put(key, copy(entity));
        return 1;
    }

    @Override
    public synchronized int updateRow(EvalCustomCaseEntity entity) {
        String key = key(entity.getSuiteId(), entity.getCaseId());
        if (!rows.containsKey(key)) {
            return 0;
        }
        rows.put(key, copy(entity));
        return 1;
    }

    @Override
    public synchronized int deleteOne(String suiteId, String caseId) {
        return rows.remove(key(suiteId, caseId)) == null ? 0 : 1;
    }

    /** Test helper: insert/replace a raw row (e.g. malformed JSON / disabled row). */
    public synchronized void rawPut(EvalCustomCaseEntity entity) {
        rows.put(key(entity.getSuiteId(), entity.getCaseId()), copy(entity));
    }

    public synchronized int size() {
        return rows.size();
    }

    public synchronized java.util.Optional<EvalCustomCaseEntity> rawGet(String suiteId, String caseId) {
        EvalCustomCaseEntity row = rows.get(key(suiteId, caseId));
        return row == null ? java.util.Optional.empty() : java.util.Optional.of(copy(row));
    }

    private static List<EvalCustomCaseEntity> ordered(java.util.Collection<EvalCustomCaseEntity> values) {
        List<EvalCustomCaseEntity> out = new ArrayList<>();
        for (EvalCustomCaseEntity v : values) {
            out.add(copy(v));
        }
        out.sort(Comparator
                .comparing(EvalCustomCaseEntity::getSuiteId,
                        Comparator.nullsFirst(Comparator.naturalOrder()))
                .thenComparing(EvalCustomCaseEntity::getCreatedAt,
                        Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(EvalCustomCaseEntity::getCaseId,
                        Comparator.nullsLast(Comparator.naturalOrder())));
        return out;
    }

    private static EvalCustomCaseEntity copy(EvalCustomCaseEntity e) {
        EvalCustomCaseEntity c = new EvalCustomCaseEntity();
        c.setSuiteId(e.getSuiteId());
        c.setCaseId(e.getCaseId());
        c.setVersion(e.getVersion());
        c.setCaseJson(e.getCaseJson());
        c.setEnabled(e.getEnabled());
        c.setSourceTraceId(e.getSourceTraceId());
        c.setSourceSessionId(e.getSourceSessionId());
        c.setSourceTrialId(e.getSourceTrialId());
        c.setCreatedBy(e.getCreatedBy());
        c.setCreatedAt(e.getCreatedAt());
        c.setUpdatedAt(e.getUpdatedAt());
        return c;
    }
}
