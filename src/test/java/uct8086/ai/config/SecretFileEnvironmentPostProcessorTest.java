package uct8086.ai.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.support.SpringFactoriesLoader;
import org.springframework.core.env.SystemEnvironmentPropertySource;

/**
 * Verifies {@code *_FILE} secret loading: common relaxed mappings, PostgreSQL
 * datasource aliases, trimming, empty/missing/directory/oversized/unreadable safety,
 * unknown variable handling, and the precedence policy (explicit env > secret file >
 * application.yml defaults).
 */
class SecretFileEnvironmentPostProcessorTest {

    private final SecretFileEnvironmentPostProcessor processor =
            new SecretFileEnvironmentPostProcessor();

    @TempDir
    Path tempDir;

    private Path file(String name, String content) throws IOException {
        Path path = tempDir.resolve(name);
        Files.writeString(path, content, StandardCharsets.UTF_8);
        return path;
    }

    @Test
    void registeredAsSpringBoot4EnvironmentPostProcessor() {
        assertThat(SpringFactoriesLoader.loadFactoryNames(
                org.springframework.boot.EnvironmentPostProcessor.class,
                getClass().getClassLoader()))
                .contains(SecretFileEnvironmentPostProcessor.class.getName());
    }

    @Test
    void mapsCommonSecretFileVariablesToRelaxedProperties() throws IOException {
        Path db = file("db", "db-secret\n");
        Path redis = file("redis", "redis-secret");
        Path api = file("api", "sk-api-secret");
        Path pg = file("postgres", "postgres-secret");
        Path vector = file("vector", "vector-secret");
        ConfigurableEnvironment env = new StandardEnvironment();

        Map<String, String> envVars = new LinkedHashMap<>();
        envVars.put("SPRING_DATASOURCE_PASSWORD_FILE", db.toString());
        envVars.put("SPRING_DATA_REDIS_PASSWORD_FILE", redis.toString());
        envVars.put("SPRING_AI_OPENAI_API_KEY_FILE", api.toString());
        envVars.put("POSTGRES_PASSWORD_FILE", pg.toString());
        envVars.put("VECTOR_PASSWORD_FILE", vector.toString());
        processor.process(env, envVars);

        assertThat(env.getProperty("spring.datasource.password")).isEqualTo("db-secret");
        assertThat(env.getProperty("SPRING_DATASOURCE_PASSWORD")).isEqualTo("db-secret");
        assertThat(env.getProperty("spring.data.redis.password")).isEqualTo("redis-secret");
        assertThat(env.getProperty("spring.ai.openai.api-key")).isEqualTo("sk-api-secret");
        assertThat(env.getProperty("SPRING_AI_OPENAI_API_KEY")).isEqualTo("sk-api-secret");
        // POSTGRES_PASSWORD placeholder used by application.yml; the more specific
        // SPRING_DATASOURCE_PASSWORD_FILE wins for the canonical Spring property.
        assertThat(env.getProperty("POSTGRES_PASSWORD")).isEqualTo("postgres-secret");
        assertThat(env.getProperty("spring.datasource.password")).isEqualTo("db-secret");
        // VECTOR_PASSWORD alias keeps vector-layer secret compatibility.
        assertThat(env.getProperty("VECTOR_PASSWORD")).isEqualTo("vector-secret");
        assertThat(env.getProperty("uct8086.ai.vector.password")).isEqualTo("vector-secret");
    }

    @Test
    void postgresPasswordFileMapsToPlaceholderAndCanonicalProperty() throws IOException {
        Path pg = file("pg-only", "postgres-secret\n");
        ConfigurableEnvironment env = new StandardEnvironment();

        processor.process(env, Map.of("POSTGRES_PASSWORD_FILE", pg.toString()));

        assertThat(env.getProperty("POSTGRES_PASSWORD")).isEqualTo("postgres-secret");
        assertThat(env.getProperty("spring.datasource.password")).isEqualTo("postgres-secret");
    }

    @Test
    void legacyPgvectorPasswordFileStillMapsToVectorPlaceholder() throws IOException {
        Path legacy = file("legacy-pgvector", "legacy-secret\n");
        ConfigurableEnvironment env = new StandardEnvironment();

        processor.process(env, Map.of("PGVECTOR_PASSWORD_FILE", legacy.toString()));

        assertThat(env.getProperty("PGVECTOR_PASSWORD")).isEqualTo("legacy-secret");
        assertThat(env.getProperty("uct8086.ai.vector.password")).isEqualTo("legacy-secret");
    }

    @Test
    void openAiApiKeyAliasFileMapsToSpringAiProperty() throws IOException {
        Path api = file("openai", "sk-openai\n");
        ConfigurableEnvironment env = new StandardEnvironment();

        processor.process(env, Map.of("OPENAI_API_KEY_FILE", api.toString()));

        assertThat(env.getProperty("spring.ai.openai.api-key")).isEqualTo("sk-openai");
        assertThat(env.getProperty("OPENAI_API_KEY")).isEqualTo("sk-openai");
    }

    @Test
    void trimsTrailingWhitespaceButPreservesInteriorContent() throws IOException {
        Path secret = file("multi", "  line1\nline2 \n");
        ConfigurableEnvironment env = new StandardEnvironment();

        processor.process(env, Map.of("SPRING_DATASOURCE_PASSWORD_FILE", secret.toString()));

        assertThat(env.getProperty("spring.datasource.password")).isEqualTo("line1\nline2");
    }

    @Test
    void emptyMissingDirectoryAndOversizedFilesAreSafelySkipped() throws IOException {
        Path empty = file("empty", " \n\t\n");
        Path large = tempDir.resolve("large");
        Files.writeString(large, "x".repeat(
                (int) SecretFileEnvironmentPostProcessor.MAX_FILE_BYTES + 1024));
        Path directory = Files.createDirectory(tempDir.resolve("dir"));
        ConfigurableEnvironment env = new StandardEnvironment();

        Map<String, String> envVars = new LinkedHashMap<>();
        envVars.put("SPRING_DATASOURCE_PASSWORD_FILE", empty.toString());
        envVars.put("SPRING_DATA_REDIS_PASSWORD_FILE", tempDir.resolve("missing").toString());
        envVars.put("SPRING_AI_OPENAI_API_KEY_FILE", directory.toString());
        envVars.put("POSTGRES_PASSWORD_FILE", large.toString());
        processor.process(env, envVars);

        assertThat(env.getProperty("spring.datasource.password")).isNull();
        assertThat(env.getProperty("spring.data.redis.password")).isNull();
        assertThat(env.getProperty("spring.ai.openai.api-key")).isNull();
        assertThat(env.getProperty("POSTGRES_PASSWORD")).isNull();
        assertThat(env.getProperty("spring.datasource.password")).isNull();
    }

    @Test
    void blankPathAndUnknownVariablesAreHandledSafely() throws IOException {
        Path secret = file("foo", "foo-secret");
        ConfigurableEnvironment env = new StandardEnvironment();

        Map<String, String> envVars = new LinkedHashMap<>();
        envVars.put("SPRING_DATASOURCE_PASSWORD_FILE", "   ");
        envVars.put("NOT_A_FILE_ENV", "ignored");
        envVars.put("SOME_UNKNOWN_SECRET_FILE", secret.toString());
        processor.process(env, envVars);

        assertThat(env.getProperty("SPRING_DATASOURCE_PASSWORD")).isNull();
        assertThat(env.getProperty("NOT_A_FILE_ENV")).isNull();
        assertThat(env.getProperty("SOME_UNKNOWN_SECRET")).isEqualTo("foo-secret");
    }

    @Test
    void explicitEnvironmentVariableWinsOverSecretFile() throws IOException {
        Path db = file("db", "file-secret");
        ConfigurableEnvironment env = new StandardEnvironment();
        // Simulate an explicit env var in the systemEnvironment source (higher precedence).
        env.getPropertySources().replace("systemEnvironment",
                new SystemEnvironmentPropertySource("systemEnvironment",
                        Map.of("SPRING_DATASOURCE_PASSWORD", "explicit-env-secret")));

        processor.process(env, Map.of("SPRING_DATASOURCE_PASSWORD_FILE", db.toString()));

        assertThat(env.getProperty("spring.datasource.password")).isEqualTo("explicit-env-secret");
        assertThat(env.getProperty("SPRING_DATASOURCE_PASSWORD")).isEqualTo("explicit-env-secret");
    }

    @Test
    void explicitPlaceholderEnvVariableWinsOverSecretFile() throws IOException {
        Path pg = file("postgres", "file-secret");
        ConfigurableEnvironment env = new StandardEnvironment();
        env.getPropertySources().replace("systemEnvironment",
                new SystemEnvironmentPropertySource("systemEnvironment",
                        Map.of("POSTGRES_PASSWORD", "explicit-postgres-secret")));

        Map<String, String> envVars = new LinkedHashMap<>();
        envVars.put("POSTGRES_PASSWORD", "explicit-postgres-secret");
        envVars.put("POSTGRES_PASSWORD_FILE", pg.toString());
        processor.process(env, envVars);

        assertThat(env.getProperty("POSTGRES_PASSWORD")).isEqualTo("explicit-postgres-secret");
        // canonical alias is not populated from the file when explicit env is present
        assertThat(env.getProperty("spring.datasource.password")).isNull();
    }

    @Test
    void applicationContextRunnerSeesBoundProperties() throws IOException {
        Path db = file("ctx-db", "ctx-db-secret\n");
        Path redis = file("ctx-redis", "ctx-redis-secret\n");
        Path api = file("ctx-api", "ctx-api-secret\n");

        new ApplicationContextRunner()
                .withInitializer(context -> processor.process(context.getEnvironment(),
                        Map.of("SPRING_DATASOURCE_PASSWORD_FILE", db.toString(),
                                "SPRING_DATA_REDIS_PASSWORD_FILE", redis.toString(),
                                "SPRING_AI_OPENAI_API_KEY_FILE", api.toString())))
                .run(context -> {
                    ConfigurableEnvironment env = context.getEnvironment();
                    assertThat(env.getProperty("spring.datasource.password"))
                            .isEqualTo("ctx-db-secret");
                    assertThat(env.getProperty("spring.data.redis.password"))
                            .isEqualTo("ctx-redis-secret");
                    Binder binder = Binder.get(env);
                    DbProperties props = binder.bind("spring.datasource",
                            Bindable.of(DbProperties.class)).get();
                    assertThat(props.getPassword()).isEqualTo("ctx-db-secret");
                    assertThat(binder.bind("spring.ai.openai.api-key", String.class).get())
                            .isEqualTo("ctx-api-secret");
                    assertThat(binder.bind("spring.data.redis.password", String.class).get())
                            .isEqualTo("ctx-redis-secret");
                });
    }

    /** Small binding target proving relaxed binding resolves the generated property. */
    static final class DbProperties {
        private String password;

        public String getPassword() {
            return password;
        }

        public void setPassword(String password) {
            this.password = password;
        }
    }
}
