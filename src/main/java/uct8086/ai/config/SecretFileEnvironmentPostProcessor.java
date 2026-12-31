package uct8086.ai.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;

/**
 * Loads container/K8s-style secret files exposed through {@code *_FILE} environment
 * variables and maps them to regular Spring configuration properties.
 *
 * <p>Examples:
 * <ul>
 *   <li>{@code SPRING_DATASOURCE_PASSWORD_FILE} → {@code spring.datasource.password}
 *       (plus the literal {@code SPRING_DATASOURCE_PASSWORD} key)</li>
 *   <li>{@code SPRING_DATA_REDIS_PASSWORD_FILE} → {@code spring.data.redis.password}</li>
 *   <li>{@code SPRING_AI_OPENAI_API_KEY_FILE} / {@code OPENAI_API_KEY_FILE} →
 *       {@code spring.ai.openai.api-key}</li>
 *   <li>{@code POSTGRES_PASSWORD_FILE} / {@code POSTGRES_USER_FILE} /
 *       {@code REDIS_PASSWORD_FILE} / {@code VECTOR_PASSWORD_FILE} (legacy
 *       {@code PGVECTOR_PASSWORD_FILE} kept as a compatibility fallback) → the
 *       corresponding placeholders used by {@code application.yml} (and, when no
 *       explicit variable is set, the canonical Spring property used by the
 *       auto-configuration).</li>
 * </ul>
 *
 * <p><b>Priority policy</b>: the generated property source is inserted immediately
 * after {@code systemEnvironment}, so precedence is:
 * <pre>
 *   command line / JVM system properties / explicit environment variables
 *     &gt; *_FILE secret file values
 *     &gt; application.yml / defaults
 * </pre>
 * An explicit non-empty environment value therefore always wins over the corresponding
 * {@code *_FILE} value; the file value wins over values/defaults in {@code application.yml}.
 *
 * <p><b>Safety</b>:
 * <ul>
 *   <li>Only the file path is read from the environment; the file content is never
 *       logged (not in info, warn or exception messages).</li>
 *   <li>Missing/unreadable/empty/oversized files and directories are safely skipped with
 *       a warning containing only the variable name and path.</li>
 *   <li>Files larger than {@value #MAX_FILE_BYTES} bytes are rejected to avoid reading
 *       unbounded data at startup.</li>
 *   <li>Content is read as UTF-8, leading/trailing whitespace and trailing newlines are
 *       trimmed, and interior content (including embedded newlines) is preserved.</li>
 *   <li>Symlinked regular files are allowed (Kubernetes Secret volumes mount files as
 *       symlinks); directories and non-regular files are skipped. Filesystem permissions
 *       control access.</li>
 *   <li>Any metric/registration/storage failure is contained; startup is never broken.</li>
 * </ul>
 */
public class SecretFileEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    private static final Logger log =
            LoggerFactory.getLogger(SecretFileEnvironmentPostProcessor.class);

    /** Name of the generated property source. */
    public static final String SOURCE_NAME = "secretFileProperties";

    /** Suffix marking an environment variable as a secret-file pointer. */
    public static final String FILE_SUFFIX = "_FILE";

    /** Maximum accepted secret file size (bytes). */
    public static final long MAX_FILE_BYTES = 64 * 1024L;

    /**
     * Environment base name → additional canonical Spring property names. The literal
     * base name is always mapped as well so {@code ${ENV_VAR:default}} placeholders in
     * {@code application.yml} resolve.
     */
    private static final Map<String, List<String>> ALIASES = Map.of(
            "OPENAI_API_KEY", List.of("spring.ai.openai.api-key"),
            "SPRING_AI_OPENAI_API_KEY", List.of("spring.ai.openai.api-key"),
            "SPRING_DATASOURCE_PASSWORD", List.of("spring.datasource.password"),
            "SPRING_DATASOURCE_USERNAME", List.of("spring.datasource.username"),
            "SPRING_DATASOURCE_URL", List.of("spring.datasource.url"),
            "SPRING_DATA_REDIS_PASSWORD", List.of("spring.data.redis.password"),
            "SPRING_DATA_REDIS_HOST", List.of("spring.data.redis.host"),
            "SPRING_DATA_REDIS_PORT", List.of("spring.data.redis.port")
    );

    /**
     * Environment-style base names that {@code application.yml} consumes through
     * placeholders, mapped to their canonical Spring property when no explicit
     * environment variable already provides the value.
     */
    private static final Map<String, String> PLACEHOLDER_ALIASES = Map.of(
            "POSTGRES_PASSWORD", "spring.datasource.password",
            "POSTGRES_USER", "spring.datasource.username",
            "REDIS_PASSWORD", "spring.data.redis.password",
            "VECTOR_PASSWORD", "uct8086.ai.vector.password",
            "VECTOR_USER", "uct8086.ai.vector.username",
            "PGVECTOR_PASSWORD", "uct8086.ai.vector.password",
            "PGVECTOR_USER", "uct8086.ai.vector.username"
    );

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment,
                                       SpringApplication application) {
        try {
            process(environment, System.getenv());
        } catch (Exception e) {
            // Never break startup because of secret file handling; log only the type.
            log.warn("[SECRET-FILE] secret file processing skipped: {}",
                    e.getClass().getSimpleName());
        }
    }

    /**
     * Apply {@code *_FILE} secret environment variables to the given environment.
     * Visible for tests (the environment variable map is injectable).
     */
    public void process(ConfigurableEnvironment environment, Map<String, String> environmentVariables) {
        if (environment == null || environmentVariables == null || environmentVariables.isEmpty()) {
            return;
        }
        Map<String, String> sorted = new TreeMap<>(environmentVariables);
        Map<String, Object> values = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : sorted.entrySet()) {
            String name = entry.getKey();
            if (name == null || !name.endsWith(FILE_SUFFIX) || name.length() <= FILE_SUFFIX.length()) {
                continue;
            }
            String rawPath = entry.getValue();
            if (rawPath == null || rawPath.isBlank()) {
                // Empty/blank path = secret file not configured (e.g. compose passthrough
                // default); skip silently so default deployments do not spam warnings.
                continue;
            }
            String baseName = name.substring(0, name.length() - FILE_SUFFIX.length());
            if (baseName.isBlank()) {
                continue;
            }
            String pathText = rawPath.trim();
            Path path;
            try {
                path = Path.of(pathText);
            } catch (InvalidPathException e) {
                log.warn("[SECRET-FILE] skip secret file for {} (invalid path: {})", name, pathText);
                continue;
            }
            String value = readSecret(name, pathText, path);
            if (value == null) {
                continue;
            }
            List<String> targetKeys = targetKeys(baseName, environmentVariables);
            for (String key : targetKeys) {
                values.put(key, value);
            }
            log.info("[SECRET-FILE] loaded secret from file for env {} (keys: {})",
                    name, targetKeys);
        }
        if (values.isEmpty()) {
            return;
        }
        MutablePropertySources sources = environment.getPropertySources();
        MapPropertySource source = new MapPropertySource(SOURCE_NAME, values);
        if (sources.contains(SOURCE_NAME)) {
            sources.replace(SOURCE_NAME, source);
            return;
        }
        if (sources.contains("systemEnvironment")) {
            sources.addAfter("systemEnvironment", source);
        } else if (sources.contains("systemProperties")) {
            sources.addAfter("systemProperties", source);
        } else {
            sources.addLast(source);
        }
    }

    /** Read and sanitize one secret file; returns {@code null} (with a warn) on any problem. */
    private String readSecret(String envName, String pathText, Path path) {
        try {
            if (!Files.isRegularFile(path)) {
                log.warn("[SECRET-FILE] skip {}: not a regular file ({})", envName, pathText);
                return null;
            }
            long size = Files.size(path);
            if (size > MAX_FILE_BYTES) {
                log.warn("[SECRET-FILE] skip {}: file exceeds {} bytes ({})",
                        envName, MAX_FILE_BYTES, pathText);
                return null;
            }
            String content = Files.readString(path, StandardCharsets.UTF_8);
            String trimmed = content == null ? "" : content.strip();
            if (trimmed.isEmpty()) {
                log.warn("[SECRET-FILE] skip {}: file is empty ({})", envName, pathText);
                return null;
            }
            return trimmed;
        } catch (IOException | SecurityException e) {
            log.warn("[SECRET-FILE] skip {}: cannot read file ({}, {})",
                    envName, pathText, e.getClass().getSimpleName());
            return null;
        } catch (Exception e) {
            log.warn("[SECRET-FILE] skip {}: unexpected error ({}, {})",
                    envName, pathText, e.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * Target property keys for one base environment name. Always includes the literal
     * base name (for {@code ${BASE:default}} placeholders); adds canonical Spring
     * property names for known aliases and {@code SPRING_*} names. Placeholder-based
     * aliases (POSTGRES_PASSWORD, REDIS_PASSWORD, VECTOR_PASSWORD, legacy
     * PGVECTOR_PASSWORD) are only added when no
     * explicit environment variable already provides that base value, so explicit env
     * always wins.
     */
    private static List<String> targetKeys(String baseName,
                                           Map<String, String> environmentVariables) {
        List<String> keys = new ArrayList<>();
        keys.add(baseName);
        List<String> aliases = ALIASES.get(baseName);
        if (aliases != null) {
            for (String alias : aliases) {
                if (!keys.contains(alias)) {
                    keys.add(alias);
                }
            }
        } else if (baseName.startsWith("SPRING_")) {
            String canonical = canonicalSpringProperty(baseName);
            if (canonical != null && !keys.contains(canonical)) {
                keys.add(canonical);
            }
        }
        String placeholderAlias = PLACEHOLDER_ALIASES.get(baseName);
        if (placeholderAlias != null && !keys.contains(placeholderAlias)) {
            String explicit = environmentVariables.get(baseName);
            if (explicit == null || explicit.isBlank()) {
                keys.add(placeholderAlias);
            }
        }
        return keys;
    }

    /**
     * Convert {@code SPRING_AI_OPENAI_API_KEY} to {@code spring.ai.openai.api-key}
     * (lowercase dot-separated, with common hyphenated suffix pairs merged).
     */
    static String canonicalSpringProperty(String baseName) {
        if (baseName == null || !baseName.startsWith("SPRING_")) {
            return null;
        }
        String rest = baseName.substring("SPRING_".length());
        if (rest.isEmpty()) {
            return null;
        }
        List<String> tokens = new ArrayList<>();
        for (String token : rest.split("_")) {
            if (!token.isEmpty()) {
                tokens.add(token.toUpperCase(Locale.ROOT));
            }
        }
        for (int i = 0; i < tokens.size() - 1; i++) {
            String pair = tokens.get(i) + "_" + tokens.get(i + 1);
            String merged = switch (pair) {
                case "API_KEY" -> "api-key";
                case "BASE_URL" -> "base-url";
                case "ACCESS_KEY" -> "access-key";
                case "SECRET_KEY" -> "secret-key";
                case "PRIVATE_KEY" -> "private-key";
                case "CLIENT_SECRET" -> "client-secret";
                default -> null;
            };
            if (merged != null) {
                tokens.set(i, merged);
                tokens.remove(i + 1);
            }
        }
        if (tokens.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder("spring");
        for (String token : tokens) {
            sb.append('.').append(token.toLowerCase(Locale.ROOT));
        }
        return sb.toString();
    }

    /** Process secret files early enough to be present before config data? Lowest precedence. */
    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }
}
