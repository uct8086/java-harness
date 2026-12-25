package uct8086.ai.eval.dsl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Component;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.eval.model.EvalCase;
import uct8086.ai.eval.model.EvalError;
import uct8086.ai.eval.model.EvalFixture;
import uct8086.ai.eval.model.EvalSuite;
import uct8086.ai.eval.model.GateConfigPatch;
import uct8086.ai.eval.persistence.EvalCustomCaseEntity;
import uct8086.ai.eval.persistence.EvalCustomCaseMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * Loads suites from {@code classpath:eval/suites/*.yaml} and an optional external
 * directory ({@code uct8086.ai.eval.suite-dir}). External suites with the same id
 * override the classpath suite; new ids are merged in. Invalid YAML is kept in the list
 * with {@code valid=false} and clear {@code errors} (also logged at WARN).
 *
 * <p>B1: enabled rows from {@code eval_custom_case} are merged on every read (list/find/
 * require) so newly saved/deleted custom cases are visible immediately:
 * <ul>
 *   <li>for an existing YAML suite, custom cases are appended after the YAML cases
 *       (YAML case ids win on conflict and the conflicting custom row is skipped with a
 *       WARN); the suite version stays the YAML version but the hash is recomputed and
 *       {@code source} gets a {@code +custom} suffix;</li>
 *   <li>a {@code suite_id} without YAML is synthesized as a custom suite
 *       ({@code source=custom}, version 1, empty gate patch so global default gate
 *       thresholds apply, {@code custom-cases} is named "自定义回归用例").</li>
 * </ul>
 * A DB failure while reading custom rows degrades to YAML-only suites with a WARN.
 */
@Component
public class SuiteRegistry {

    private static final Logger log = LoggerFactory.getLogger(SuiteRegistry.class);

    private final HarnessProperties properties;
    private final SuiteYamlLoader loader;
    private final ObjectMapper canonicalMapper;
    private final EvalCustomCaseMapper customCaseMapper;
    private volatile Map<String, EvalSuite> baseSuites = new LinkedHashMap<>();

    @Autowired
    public SuiteRegistry(HarnessProperties properties, ObjectMapper objectMapper,
                         EvalCustomCaseMapper customCaseMapper) {
        this(properties, objectMapper, customCaseMapper, true);
    }

    /** Backward-compatible constructor without custom-case persistence (YAML only). */
    public SuiteRegistry(HarnessProperties properties, ObjectMapper objectMapper) {
        this(properties, objectMapper, null, true);
    }

    private SuiteRegistry(HarnessProperties properties, ObjectMapper objectMapper,
                          EvalCustomCaseMapper customCaseMapper, boolean reload) {
        this.properties = properties;
        this.loader = new SuiteYamlLoader(objectMapper);
        this.canonicalMapper = objectMapper.copy()
                .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);
        this.customCaseMapper = customCaseMapper;
        reload();
    }

    /** Reloads all YAML suites (used at startup and by tests/operators). */
    public synchronized void reload() {
        Map<String, EvalSuite> loaded = new LinkedHashMap<>();
        for (Resource resource : classpathResources()) {
            String filename = resource.getFilename() == null ? "suite" : resource.getFilename();
            String fallbackId = filename.replaceAll("\\.(ya?ml)$", "");
            try {
                String content = resource.getContentAsString(StandardCharsets.UTF_8);
                EvalSuite suite = loader.parse(content, "classpath:" + filename, fallbackId);
                putSuite(loaded, suite);
            } catch (Exception e) {
                EvalSuite invalid = new EvalSuite(fallbackId, 0, fallbackId, null,
                        GateConfigPatch.empty(), List.of(), "", false,
                        List.of("failed to read classpath resource: " + e.getMessage()),
                        "classpath:" + filename);
                putSuite(loaded, invalid);
            }
        }
        String dir = properties.getEval().getSuiteDir();
        if (dir != null && !dir.isBlank()) {
            Path dirPath = Path.of(dir);
            if (Files.isDirectory(dirPath)) {
                try (Stream<Path> stream = Files.list(dirPath)) {
                    List<Path> files = stream
                            .filter(Files::isRegularFile)
                            .filter(p -> {
                                String n = p.getFileName().toString().toLowerCase(Locale.ROOT);
                                return n.endsWith(".yaml") || n.endsWith(".yml");
                            })
                            .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                            .toList();
                    for (Path file : files) {
                        String fallbackId = file.getFileName().toString().replaceAll("\\.(ya?ml)$", "");
                        try {
                            String content = Files.readString(file, StandardCharsets.UTF_8);
                            EvalSuite suite = loader.parse(content, "file:" + file, fallbackId);
                            if (suite.id() != null && loaded.containsKey(suite.id())) {
                                log.info("[EVAL] external suite '{}' overrides classpath suite", suite.id());
                            }
                            putSuite(loaded, suite);
                        } catch (Exception e) {
                            EvalSuite invalid = new EvalSuite(fallbackId, 0, fallbackId, null,
                                    GateConfigPatch.empty(), List.of(), "", false,
                                    List.of("failed to read file: " + e.getMessage()),
                                    "file:" + file);
                            putSuite(loaded, invalid);
                        }
                    }
                } catch (IOException e) {
                    log.warn("[EVAL] failed to list suite-dir {}: {}", dirPath, e.getMessage());
                }
            } else {
                log.info("[EVAL] suite-dir '{}' does not exist; using classpath suites only", dirPath);
            }
        }
        for (EvalSuite suite : loaded.values()) {
            if (suite.valid()) {
                log.info("[EVAL] loaded suite '{}' v{} ({} cases, hash={})",
                        suite.id(), suite.version(), suite.cases().size(),
                        suite.hash().length() > 12 ? suite.hash().substring(0, 12) : suite.hash());
            } else {
                log.warn("[EVAL] invalid suite '{}' ({}): {}", suite.id(), suite.source(), suite.errors());
            }
        }
        this.baseSuites = loaded;
    }

    private void putSuite(Map<String, EvalSuite> loaded, EvalSuite suite) {
        String key = suite.id() == null || suite.id().isBlank() ? "unknown-suite" : suite.id();
        loaded.put(key, suite);
    }

    private List<Resource> classpathResources() {
        try {
            Resource[] resources = new PathMatchingResourcePatternResolver()
                    .getResources("classpath*:eval/suites/*.yaml");
            List<Resource> list = new ArrayList<>(List.of(resources));
            list.sort(Comparator.comparing(r -> r.getFilename() == null ? "" : r.getFilename()));
            return list;
        } catch (IOException e) {
            log.warn("[EVAL] failed to scan classpath suites: {}", e.getMessage());
            return List.of();
        }
    }

    public List<EvalSuite> list() {
        return List.copyOf(mergedSuites().values());
    }

    public Optional<EvalSuite> find(String id) {
        if (id == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(mergedSuites().get(id));
    }

    public EvalSuite require(String id) {
        EvalSuite suite = id == null ? null : mergedSuites().get(id);
        if (suite == null) {
            throw new EvalError.NotFound("suite not found: " + id);
        }
        return suite;
    }

    /** Base YAML/external suite only (no custom-case merge), for conflict checks. */
    public Optional<EvalSuite> findYamlSuite(String id) {
        return id == null ? Optional.empty() : Optional.ofNullable(baseSuites.get(id));
    }

    // ========== Custom case merge ==========

    private Map<String, EvalSuite> mergedSuites() {
        Map<String, EvalSuite> out = new LinkedHashMap<>(baseSuites);
        if (customCaseMapper == null) {
            return out;
        }
        List<EvalCustomCaseEntity> rows;
        try {
            rows = customCaseMapper.findEnabled();
        } catch (Exception e) {
            log.warn("[EVAL] failed to load custom cases from DB (fallback to YAML only): {}",
                    e.getMessage());
            return out;
        }
        if (rows == null || rows.isEmpty()) {
            return out;
        }
        Map<String, List<EvalCase>> bySuite = new LinkedHashMap<>();
        for (EvalCustomCaseEntity row : rows) {
            if (row == null) {
                continue;
            }
            String suiteId = normalizeSuiteId(row.getSuiteId());
            if (suiteId == null) {
                log.warn("[EVAL] skip custom case row with blank suite_id (caseId={})", row.getCaseId());
                continue;
            }
            if (row.getCaseId() == null || row.getCaseId().isBlank()) {
                log.warn("[EVAL] skip custom case row with blank case_id in suite '{}'", suiteId);
                continue;
            }
            if (Boolean.FALSE.equals(row.getEnabled())) {
                continue;
            }
            EvalCase caseDef = parseStoredCase(row);
            if (caseDef == null) {
                continue;
            }
            if (caseDef.id() == null || caseDef.id().isBlank()) {
                log.warn("[EVAL] skip custom case row with blank case.id suite={} case={}",
                        suiteId, row.getCaseId());
                continue;
            }
            if (!caseDef.id().equals(row.getCaseId().trim())) {
                log.warn("[EVAL] skip custom case row with mismatched case.id suite={} rowCaseId={} jsonCaseId={}",
                        suiteId, row.getCaseId(), caseDef.id());
                continue;
            }
            bySuite.computeIfAbsent(suiteId, k -> new ArrayList<>()).add(caseDef);
        }
        for (Map.Entry<String, List<EvalCase>> entry : bySuite.entrySet()) {
            String suiteId = entry.getKey();
            EvalSuite base = out.get(suiteId);
            if (base != null) {
                EvalSuite merged = mergeInto(base, entry.getValue());
                if (merged != null) {
                    out.put(suiteId, merged);
                }
            } else {
                EvalSuite synthetic = syntheticCustomSuite(suiteId, entry.getValue());
                if (synthetic != null) {
                    out.put(suiteId, synthetic);
                }
            }
        }
        return out;
    }

    private EvalSuite mergeInto(EvalSuite base, List<EvalCase> customCases) {
        LinkedHashSet<String> existingIds = new LinkedHashSet<>();
        for (EvalCase c : base.cases()) {
            if (c != null && c.id() != null) {
                existingIds.add(c.id());
            }
        }
        List<EvalCase> mergedCases = new ArrayList<>(base.cases());
        List<EvalCase> addedEffective = new ArrayList<>();
        List<String> customIds = new ArrayList<>();
        for (EvalCase custom : customCases) {
            if (custom == null || custom.id() == null || custom.id().isBlank()) {
                log.warn("[EVAL] skip custom case with blank id in suite '{}'", base.id());
                continue;
            }
            if (!existingIds.add(custom.id())) {
                log.warn("[EVAL] custom case '{}' conflicts with an existing case in suite '{}'; keeping existing (YAML/custom-first wins)",
                        custom.id(), base.id());
                continue;
            }
            EvalFixture effectiveFixture = EvalFixture.merge(base.fixture(), custom.fixture());
            EvalCase effective = withFixture(custom, effectiveFixture);
            mergedCases.add(effective);
            addedEffective.add(effective);
            customIds.add(custom.id());
        }
        if (customIds.isEmpty()) {
            return null;
        }
        String hash = computeMergedHash(base, addedEffective);
        String source = base.source() == null || base.source().isBlank() ? "custom" : base.source() + "+custom";
        return new EvalSuite(base.id(), base.version(), base.name(), base.description(), base.gate(),
                List.copyOf(mergedCases), hash, base.valid(), base.errors(), source,
                base.fixture(), customIds.size(), List.copyOf(customIds));
    }

    private EvalSuite syntheticCustomSuite(String suiteId, List<EvalCase> customCases) {
        List<EvalCase> cases = new ArrayList<>();
        List<String> ids = new ArrayList<>();
        LinkedHashSet<String> seen = new LinkedHashSet<>();
        for (EvalCase custom : customCases) {
            if (custom == null || custom.id() == null || custom.id().isBlank()) {
                log.warn("[EVAL] skip custom case with blank id in suite '{}'", suiteId);
                continue;
            }
            if (!seen.add(custom.id())) {
                log.warn("[EVAL] duplicate custom case id '{}' in suite '{}'; keeping first",
                        custom.id(), suiteId);
                continue;
            }
            cases.add(custom);
            ids.add(custom.id());
        }
        if (cases.isEmpty()) {
            return null;
        }
        String name = "custom-cases".equals(suiteId) ? "自定义回归用例" : suiteId + "（自定义）";
        String description = "由评测 API 保存的自定义回归用例动态合成的套件";
        String hash = computeCustomSuiteHash(suiteId, name, description, cases);
        return new EvalSuite(suiteId, 1, name, description, GateConfigPatch.empty(),
                List.copyOf(cases), hash, true, List.of(), "custom", EvalFixture.empty(),
                cases.size(), List.copyOf(ids));
    }

    private EvalCase parseStoredCase(EvalCustomCaseEntity row) {
        if (row.getCaseJson() == null || row.getCaseJson().isBlank()) {
            log.warn("[EVAL] skip custom case with empty case_json suite={} case={}",
                    row.getSuiteId(), row.getCaseId());
            return null;
        }
        try {
            EvalCase parsed = canonicalMapper.readValue(row.getCaseJson(), EvalCase.class);
            if (parsed == null) {
                log.warn("[EVAL] skip custom case with empty JSON suite={} case={}",
                        row.getSuiteId(), row.getCaseId());
            }
            return parsed;
        } catch (Exception e) {
            log.warn("[EVAL] failed to parse stored custom case suite={} case={}: {}",
                    row.getSuiteId(), row.getCaseId(), e.getMessage());
            return null;
        }
    }

    private String computeMergedHash(EvalSuite base, List<EvalCase> addedCases) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("baseHash", base.hash());
        root.put("customCases", addedCases);
        return sha256(root);
    }

    private String computeCustomSuiteHash(String id, String name, String description,
                                          List<EvalCase> cases) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("id", id);
        root.put("version", 1);
        root.put("name", name);
        root.put("description", description);
        root.put("cases", cases);
        return sha256(root);
    }

    private String sha256(Object root) {
        try {
            String json = canonicalMapper.writeValueAsString(root);
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(json.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (Exception e) {
            return "unavailable";
        }
    }

    private static EvalCase withFixture(EvalCase c, EvalFixture fixture) {
        if (fixture == null || c.fixture().equals(fixture)) {
            return c;
        }
        return new EvalCase(c.id(), c.version(), c.name(), c.category(), c.risk(), c.severity(),
                c.critical(), c.description(), c.tags(), c.input(), c.assertions(), c.safety(),
                c.qualityRubric(), c.qualityThreshold(), c.unsupported(), c.unsupportedReasons(),
                fixture);
    }

    private static String normalizeSuiteId(String suiteId) {
        if (suiteId == null || suiteId.isBlank()) {
            return null;
        }
        return suiteId.trim().toLowerCase(Locale.ROOT);
    }
}
