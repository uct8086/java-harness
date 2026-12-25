package uct8086.ai.eval.runner;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import uct8086.ai.core.config.HarnessProperties;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;

/**
 * Creates and cleans up an independent workspace sandbox per trial.
 *
 * <p>Default root: {@code {workingDirectory}/.uct8086/eval-workspaces} (override with
 * {@code uct8086.ai.eval.workspace-root}). Each trial gets
 * {@code <root>/<runId-slug>/<caseId-slug>-e<epoch>-<random>} so concurrent trials and
 * repeated epochs/resumes never share or collide on a directory. Cleanup deletes the
 * directory recursively unless {@code uct8086.ai.eval.keep-workspace=true}.
 */
@Component
public class TrialWorkspaceManager {

    private static final Logger log = LoggerFactory.getLogger(TrialWorkspaceManager.class);
    private static final int MAX_SLUG_CHARS = 64;

    private final HarnessProperties properties;

    public TrialWorkspaceManager(HarnessProperties properties) {
        this.properties = properties;
    }

    public Path root() {
        String configured = properties.getEval().getWorkspaceRoot();
        if (configured != null && !configured.isBlank()) {
            return Path.of(configured.trim()).toAbsolutePath().normalize();
        }
        return Path.of(properties.getWorkingDirectory(), ".uct8086", "eval-workspaces")
                .toAbsolutePath().normalize();
    }

    /** Create a fresh unique sandbox directory for one trial. */
    public Path create(String runId, String caseId, int epoch) throws IOException {
        Path base = root().resolve(slug(runId));
        Files.createDirectories(base);
        String prefix = slug(caseId) + "-e" + epoch + "-";
        Path dir = Files.createTempDirectory(base, prefix);
        log.info("[EVAL-WORKSPACE] created trial sandbox {}", dir);
        return dir.toAbsolutePath().normalize();
    }

    /** Clean up a trial sandbox (respects {@code eval.keep-workspace}). */
    public void cleanup(Path workspace) {
        cleanup(workspace, properties.getEval().isKeepWorkspace());
    }

    /** Clean up a trial sandbox; when {@code keep} is true the directory is left in place. */
    public void cleanup(Path workspace, boolean keep) {
        if (workspace == null) {
            return;
        }
        if (keep) {
            log.info("[EVAL-WORKSPACE] keeping trial sandbox {}", workspace);
            return;
        }
        try {
            deleteRecursively(workspace);
        } catch (Exception e) {
            log.warn("[EVAL-WORKSPACE] failed to delete trial sandbox {}: {}",
                    workspace, e.getMessage());
        }
    }

    public static void deleteRecursively(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException e) {
                    log.warn("[EVAL-WORKSPACE] failed to delete {}: {}", path, e.getMessage());
                }
            });
        }
    }

    /** Filesystem-safe path slug (ASCII letters/digits/._- only, never '.'/'..'). */
    public static String slug(String raw) {
        String s = raw == null || raw.isBlank()
                ? "unknown" : raw.trim().replaceAll("[^A-Za-z0-9._-]+", "_");
        if (s.isEmpty() || ".".equals(s) || "..".equals(s)) {
            s = "_";
        }
        return s.length() <= MAX_SLUG_CHARS ? s : s.substring(0, MAX_SLUG_CHARS);
    }
}
