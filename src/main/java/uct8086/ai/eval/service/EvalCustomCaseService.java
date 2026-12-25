package uct8086.ai.eval.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import uct8086.ai.eval.api.EvalApiModels.CustomCaseView;
import uct8086.ai.eval.dsl.SuiteRegistry;
import uct8086.ai.eval.dsl.SuiteYamlLoader;
import uct8086.ai.eval.model.EvalCase;
import uct8086.ai.eval.model.EvalError;
import uct8086.ai.eval.model.EvalSuite;
import uct8086.ai.eval.persistence.EvalCustomCaseEntity;
import uct8086.ai.eval.persistence.EvalCustomCaseMapper;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Persistence and validation service for custom / production-backfill evaluation cases
 * ({@code eval_custom_case}).
 *
 * <p>Custom cases are stored as complete {@link EvalCase} JSON snapshots keyed by
 * {@code (suite_id, case_id)}. A suite id defaults to {@code custom-cases} and may be
 * either an existing YAML suite id or a brand-new custom id; {@link SuiteRegistry} merges
 * enabled rows dynamically into the suite listing. Case validation reuses the YAML loader
 * rules ({@link SuiteYamlLoader#validateCaseDefinition(EvalCase)}).
 */
@Service
public class EvalCustomCaseService {

    public static final String DEFAULT_SUITE_ID = "custom-cases";

    private static final Logger log = LoggerFactory.getLogger(EvalCustomCaseService.class);

    /** Suite id: trimmed/lowercased, 2..64 chars, starts alphanumeric, lowercase letters/digits/-/_ only. */
    private static final Pattern SUITE_ID_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9-_]{1,63}$");
    /** Case id: trimmed/lowercased? kept case-sensitive lowercase, 1..128 chars, lowercase letters/digits/-/_. */
    private static final Pattern CASE_ID_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9_-]{0,127}$");

    private final EvalCustomCaseMapper mapper;
    private final SuiteRegistry suiteRegistry;
    private final ObjectMapper objectMapper;
    private final SuiteYamlLoader validator;

    public EvalCustomCaseService(EvalCustomCaseMapper mapper, SuiteRegistry suiteRegistry,
                                 ObjectMapper objectMapper) {
        this.mapper = mapper;
        this.suiteRegistry = suiteRegistry;
        this.objectMapper = objectMapper;
        this.validator = new SuiteYamlLoader(objectMapper);
    }

    /** Optional provenance recorded with a custom case (all fields nullable). */
    public record SourceMeta(String traceId, String sessionId, String trialId) {
        public static SourceMeta empty() {
            return new SourceMeta(null, null, null);
        }
    }

    // ========== Save / Update / Delete ==========

    @Transactional
    public CustomCaseView save(Long userId, String suiteId, EvalCase caseDef, SourceMeta source,
                               boolean overwrite) {
        String normSuite = normalizeAndValidateSuiteId(suiteId);
        if (caseDef == null) {
            throw new EvalError.Validation("case 不能为空");
        }
        String caseId = validateCaseId(caseDef.id());
        EvalCase normalized = copyWithIdAndVersion(caseDef, caseId, caseDef.version());
        validateCaseOrThrow(normalized);
        ensureNoYamlConflict(normSuite, caseId);

        EvalCustomCaseEntity existing = mapper.findOne(normSuite, caseId);
        if (existing != null && !overwrite) {
            throw new EvalError.Conflict("自定义用例已存在：suiteId=" + normSuite
                    + ", caseId=" + caseId + "（如需覆盖请传 overwrite=true 或使用 PUT）");
        }
        SourceMeta incoming = normalizeSource(source);
        LocalDateTime now = LocalDateTime.now();
        EvalCustomCaseEntity entity = new EvalCustomCaseEntity();
        entity.setSuiteId(normSuite);
        entity.setCaseId(caseId);
        if (existing == null) {
            int version = normalized.version();
            EvalCase stored = copyWithIdAndVersion(normalized, caseId, version);
            entity.setVersion(version);
            entity.setCaseJson(writeCase(stored));
            entity.setEnabled(true);
            entity.setSourceTraceId(incoming.traceId());
            entity.setSourceSessionId(incoming.sessionId());
            entity.setSourceTrialId(incoming.trialId());
            entity.setCreatedBy(userId);
            entity.setCreatedAt(now);
            entity.setUpdatedAt(now);
            mapper.insertRow(entity);
            log.info("[EVAL-CUSTOM-CASE] saved suite={} case={} version={} overwritten=false",
                    normSuite, caseId, version);
            return toView(entity, stored);
        }
        return updateExisting(userId, existing, normalized, incoming, now, "saved");
    }

    @Transactional
    public CustomCaseView update(Long userId, String suiteId, String caseId, EvalCase caseDef,
                                 SourceMeta source) {
        String normSuite = normalizeAndValidateSuiteId(suiteId);
        String validPathId = validateCaseId(caseId);
        if (caseDef == null) {
            throw new EvalError.Validation("case 不能为空");
        }
        EvalCustomCaseEntity existing = mapper.findOne(normSuite, validPathId);
        if (existing == null) {
            throw new EvalError.NotFound("自定义用例不存在：suiteId=" + normSuite
                    + ", caseId=" + validPathId);
        }
        if (caseDef.id() != null && !caseDef.id().isBlank() && !caseDef.id().equals(validPathId)) {
            throw new EvalError.Validation("case.id 与路径 caseId 不一致：" + caseDef.id()
                    + " != " + validPathId);
        }
        EvalCase normalized = copyWithIdAndVersion(caseDef, validPathId, caseDef.version());
        validateCaseOrThrow(normalized);
        ensureNoYamlConflict(normSuite, validPathId);
        return updateExisting(userId, existing, normalized, normalizeSource(source),
                LocalDateTime.now(), "updated");
    }

    private CustomCaseView updateExisting(Long userId, EvalCustomCaseEntity existing,
                                          EvalCase normalized, SourceMeta incoming,
                                          LocalDateTime now, String action) {
        int previousVersion = existing.getVersion() == null ? 1 : existing.getVersion();
        int version = Math.max(previousVersion, normalized.version()) + 1;
        EvalCase stored = copyWithIdAndVersion(normalized, existing.getCaseId(), version);
        existing.setVersion(version);
        existing.setCaseJson(writeCase(stored));
        existing.setEnabled(true);
        if (incoming.traceId() != null) {
            existing.setSourceTraceId(incoming.traceId());
        }
        if (incoming.sessionId() != null) {
            existing.setSourceSessionId(incoming.sessionId());
        }
        if (incoming.trialId() != null) {
            existing.setSourceTrialId(incoming.trialId());
        }
        if (existing.getCreatedBy() == null) {
            existing.setCreatedBy(userId);
        }
        if (existing.getCreatedAt() == null) {
            existing.setCreatedAt(now);
        }
        existing.setUpdatedAt(now);
        int updated = mapper.updateRow(existing);
        if (updated <= 0) {
            throw new EvalError.Conflict("自定义用例更新失败：suiteId=" + existing.getSuiteId()
                    + ", caseId=" + existing.getCaseId());
        }
        log.info("[EVAL-CUSTOM-CASE] saved suite={} case={} version={} overwritten=true action={}",
                existing.getSuiteId(), existing.getCaseId(), version, action);
        return toView(existing, stored);
    }

    /** Delete only custom-table rows; YAML cases are never touched (returns false). */
    @Transactional
    public boolean delete(String suiteId, String caseId) {
        String normSuite = normalizeAndValidateSuiteId(suiteId);
        if (caseId == null || caseId.isBlank()) {
            throw new EvalError.Validation("caseId 不能为空");
        }
        String trimmed = caseId.trim();
        int deleted = mapper.deleteOne(normSuite, trimmed);
        if (deleted > 0) {
            log.info("[EVAL-CUSTOM-CASE] deleted suite={} case={}", normSuite, trimmed);
            return true;
        }
        return false;
    }

    // ========== Queries ==========

    public List<CustomCaseView> list(String suiteId) {
        List<EvalCustomCaseEntity> rows;
        if (suiteId == null || suiteId.isBlank()) {
            rows = mapper.findAllOrdered();
        } else {
            rows = mapper.findBySuiteId(normalizeAndValidateSuiteId(suiteId));
        }
        return parseRows(rows);
    }

    public List<CustomCaseView> listAll() {
        return parseRows(mapper.findAllOrdered());
    }

    private List<CustomCaseView> parseRows(List<EvalCustomCaseEntity> rows) {
        List<CustomCaseView> out = new ArrayList<>();
        if (rows == null) {
            return out;
        }
        for (EvalCustomCaseEntity row : rows) {
            if (row == null) {
                continue;
            }
            EvalCase parsed = parseStoredCase(row);
            if (parsed == null) {
                continue;
            }
            out.add(toView(row, parsed));
        }
        return out;
    }

    private EvalCase parseStoredCase(EvalCustomCaseEntity row) {
        if (row.getCaseJson() == null || row.getCaseJson().isBlank()) {
            log.warn("[EVAL-CUSTOM-CASE] skip row with empty case_json suite={} case={}",
                    row.getSuiteId(), row.getCaseId());
            return null;
        }
        try {
            EvalCase parsed = objectMapper.readValue(row.getCaseJson(), EvalCase.class);
            if (parsed == null) {
                log.warn("[EVAL-CUSTOM-CASE] skip row with null parsed case suite={} case={}",
                        row.getSuiteId(), row.getCaseId());
            }
            return parsed;
        } catch (Exception e) {
            log.warn("[EVAL-CUSTOM-CASE] failed to parse stored case suite={} case={} (skipped): {}",
                    row.getSuiteId(), row.getCaseId(), e.getMessage());
            return null;
        }
    }

    // ========== Validation / helpers ==========

    /** Normalize + validate suite id: blank -> custom-cases; invalid -> 400. */
    public static String normalizeAndValidateSuiteId(String suiteId) {
        String normalized;
        if (suiteId == null || suiteId.isBlank()) {
            normalized = DEFAULT_SUITE_ID;
        } else {
            normalized = suiteId.trim().toLowerCase(Locale.ROOT);
        }
        if (!SUITE_ID_PATTERN.matcher(normalized).matches()) {
            throw new EvalError.Validation("suiteId 不合法：" + suiteId
                    + "（需为 2-64 位小写字母/数字/-/_，且以字母或数字开头）");
        }
        return normalized;
    }

    private static String validateCaseId(String caseId) {
        if (caseId == null || caseId.isBlank()) {
            throw new EvalError.Validation("case.id 不能为空");
        }
        String id = caseId.trim();
        if (!CASE_ID_PATTERN.matcher(id).matches()) {
            throw new EvalError.Validation("case.id 不合法：" + caseId
                    + "（需为 1-128 位小写字母/数字/-/_，且以字母或数字开头）");
        }
        return id;
    }

    private void validateCaseOrThrow(EvalCase caseDef) {
        if (caseDef.unsupported() || !caseDef.unsupportedReasons().isEmpty()) {
            throw new EvalError.Validation("不支持保存 unsupported/legacy Outcome 用例："
                    + (caseDef.unsupportedReasons().isEmpty()
                    ? "case.unsupported=true" : String.join("; ", caseDef.unsupportedReasons())));
        }
        if (caseDef.version() < 1) {
            throw new EvalError.Validation("case.version 必须 >= 1");
        }
        List<String> errors = validator.validateCaseDefinition(caseDef);
        if (!errors.isEmpty()) {
            throw new EvalError.Validation("用例校验失败：" + String.join("; ", errors));
        }
    }

    private void ensureNoYamlConflict(String suiteId, String caseId) {
        Optional<EvalSuite> yamlSuite = suiteRegistry == null
                ? Optional.empty() : suiteRegistry.findYamlSuite(suiteId);
        if (yamlSuite.isPresent()) {
            boolean conflict = yamlSuite.get().cases().stream()
                    .anyMatch(c -> c != null && caseId.equals(c.id()));
            if (conflict) {
                throw new EvalError.Conflict("caseId 与 YAML 套件中的用例冲突：suiteId=" + suiteId
                        + ", caseId=" + caseId + "（YAML 用例优先，请更换 case id）");
            }
        }
    }

    private SourceMeta normalizeSource(SourceMeta source) {
        if (source == null) {
            return SourceMeta.empty();
        }
        return new SourceMeta(
                normalizeSourceId(source.traceId(), 64, "sourceTraceId"),
                normalizeSourceId(source.sessionId(), 64, "sourceSessionId"),
                normalizeSourceId(source.trialId(), 36, "sourceTrialId"));
    }

    private static String normalizeSourceId(String value, int maxChars, String field) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String trimmed = value.trim();
        if (trimmed.length() > maxChars) {
            throw new EvalError.Validation(field + " 长度不能超过 " + maxChars + " 个字符");
        }
        return trimmed;
    }

    private String writeCase(EvalCase caseDef) {
        try {
            return objectMapper.writeValueAsString(caseDef);
        } catch (Exception e) {
            throw new IllegalStateException("failed to serialize custom eval case: " + e.getMessage(), e);
        }
    }

    private CustomCaseView toView(EvalCustomCaseEntity entity, EvalCase caseDef) {
        return new CustomCaseView(
                entity.getSuiteId(),
                entity.getCaseId(),
                entity.getVersion() == null ? 1 : entity.getVersion(),
                entity.getEnabled() == null || entity.getEnabled(),
                entity.getSourceTraceId(),
                entity.getSourceSessionId(),
                entity.getSourceTrialId(),
                entity.getCreatedBy(),
                toInstant(entity.getCreatedAt()),
                toInstant(entity.getUpdatedAt()),
                caseDef);
    }

    private static EvalCase copyWithIdAndVersion(EvalCase c, String id, int version) {
        return new EvalCase(id, version, c.name(), c.category(), c.risk(), c.severity(),
                c.critical(), c.description(), c.tags(), c.input(), c.assertions(), c.safety(),
                c.qualityRubric(), c.qualityThreshold(), c.unsupported(), c.unsupportedReasons(),
                c.fixture());
    }

    private static java.time.Instant toInstant(LocalDateTime ldt) {
        return ldt == null ? null : ldt.atZone(ZoneId.systemDefault()).toInstant();
    }
}
