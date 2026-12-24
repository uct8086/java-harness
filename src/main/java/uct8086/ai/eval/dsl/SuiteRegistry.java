package uct8086.ai.eval.dsl;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Component;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.eval.model.EvalError;
import uct8086.ai.eval.model.EvalSuite;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * Loads suites from {@code classpath:eval/suites/*.yaml} and an optional external
 * directory ({@code uct8086.ai.eval.suite-dir}). External suites with the same id
 * override the classpath suite; new ids are merged in. Invalid YAML is kept in the list
 * with {@code valid=false} and clear {@code errors} (also logged at WARN).
 */
@Component
public class SuiteRegistry {

    private static final Logger log = LoggerFactory.getLogger(SuiteRegistry.class);

    private final HarnessProperties properties;
    private final SuiteYamlLoader loader;
    private volatile Map<String, EvalSuite> suites = new LinkedHashMap<>();

    public SuiteRegistry(HarnessProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.loader = new SuiteYamlLoader(objectMapper);
        reload();
    }

    /** Reloads all suites (used at startup and by tests/operators). */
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
                        uct8086.ai.eval.model.GateConfigPatch.empty(), List.of(), "", false,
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
                                String n = p.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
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
                                    uct8086.ai.eval.model.GateConfigPatch.empty(), List.of(), "", false,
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
        this.suites = loaded;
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
        return List.copyOf(suites.values());
    }

    public Optional<EvalSuite> find(String id) {
        return Optional.ofNullable(id == null ? null : suites.get(id));
    }

    public EvalSuite require(String id) {
        EvalSuite suite = id == null ? null : suites.get(id);
        if (suite == null) {
            throw new EvalError.NotFound("suite not found: " + id);
        }
        return suite;
    }
}
