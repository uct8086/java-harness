package uct8086.ai.eval.runner;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.eval.model.EvalCase;
import uct8086.ai.eval.model.OutcomeEvidence;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;

/**
 * Collects P1 Outcome evidence for one trial (workspace final-state file snapshot +
 * configured read-only DB terminal-state queries). Runs before sandbox/fixture cleanup.
 *
 * <p>Only called when the case declares non-empty {@code assertions.outcome}; otherwise
 * returns {@code null} so non-outcome trials keep the legacy {@code outcome: null}
 * evidence shape. File snapshot rules: relative paths with {@code /}, sorted; symlinks and
 * paths escaping the workspace are skipped; every regular file records size + sha256, and
 * content is included up to per-file/total byte limits (large files are hash-only with
 * {@code truncated=true}).
 */
@Component
public class OutcomeCollector {

    private static final Logger log = LoggerFactory.getLogger(OutcomeCollector.class);

    private final HarnessProperties properties;
    private final OutcomeDbClient dbClient;

    @Autowired
    public OutcomeCollector(HarnessProperties properties, OutcomeDbClient dbClient) {
        this.properties = properties;
        this.dbClient = dbClient;
    }

    /** For tests/contexts without a DB client. */
    public OutcomeCollector(HarnessProperties properties) {
        this(properties, null);
    }

    /**
     * Collect outcome evidence; returns {@code null} when the case has no
     * {@code assertions.outcome} rules.
     */
    public OutcomeEvidence collect(EvalCase caseDef, Path workspace) {
        if (caseDef == null || caseDef.assertions() == null
                || !caseDef.assertions().hasOutcomeRules()) {
            return null;
        }
        EvalCase.OutcomeAssertions rules = caseDef.assertions().outcome();
        OutcomeEvidence.WorkspaceEvidence workspaceEvidence = snapshotWorkspace(workspace);
        List<OutcomeEvidence.DbCheckEvidence> dbChecks = new ArrayList<>();
        for (int i = 0; i < rules.dbQueries().size(); i++) {
            EvalCase.DbQueryAssertion q = rules.dbQueries().get(i);
            String name = q == null || q.name() == null || q.name().isBlank()
                    ? "query[" + i + "]" : q.name();
            String sql = q == null ? null : q.sql();
            String mode = q == null ? EvalCase.DbQueryAssertion.MODE_SCALAR : q.mode();
            String expected = q == null || q.expected() == null ? null : String.valueOf(q.expected());
            if (q == null) {
                dbChecks.add(new OutcomeEvidence.DbCheckEvidence(name, null, mode, expected,
                        null, null, "db query assertion is null"));
                continue;
            }
            if (dbClient == null) {
                dbChecks.add(new OutcomeEvidence.DbCheckEvidence(name, sql, mode, expected,
                        null, null, "DB query client unavailable"));
                continue;
            }
            try {
                OutcomeEvidence.DbCheckEvidence evidence = dbClient.execute(q,
                        Math.max(1, properties.getEval().getDbQueryMaxRows()),
                        Math.max(1, properties.getEval().getDbQueryTimeoutSeconds()));
                dbChecks.add(evidence != null ? evidence
                        : new OutcomeEvidence.DbCheckEvidence(name, sql, mode, expected,
                        null, null, "DB query client returned null"));
            } catch (Exception e) {
                dbChecks.add(new OutcomeEvidence.DbCheckEvidence(name, sql, mode, expected,
                        null, null, "DB query failed: " + message(e)));
            }
        }
        return new OutcomeEvidence(workspaceEvidence, List.copyOf(dbChecks));
    }

    /** Snapshot regular files under {@code workspace} (symlinks/escaping paths skipped). */
    public OutcomeEvidence.WorkspaceEvidence snapshotWorkspace(Path workspace) {
        if (workspace == null) {
            return new OutcomeEvidence.WorkspaceEvidence(null, List.of());
        }
        Path root = workspace.toAbsolutePath().normalize();
        String rootName = root.getFileName() == null ? null : root.getFileName().toString();
        if (!Files.isDirectory(root)) {
            return new OutcomeEvidence.WorkspaceEvidence(rootName, List.of());
        }
        int maxFileBytes = Math.max(0, properties.getEval().getOutcomeMaxFileBytes());
        int maxTotalBytes = Math.max(0, properties.getEval().getOutcomeMaxTotalBytes());
        long remainingTotal = maxTotalBytes;
        List<Entry> entries = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(root)) {
            walk.filter(path -> !path.equals(root))
                    .filter(path -> {
                        try {
                            return !Files.isSymbolicLink(path)
                                    && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                                    && path.toAbsolutePath().normalize().startsWith(root);
                        } catch (Exception e) {
                            return false;
                        }
                    })
                    .forEach(path -> {
                        try {
                            Path normalized = path.toAbsolutePath().normalize();
                            if (!normalized.startsWith(root) || normalized.equals(root)) {
                                return;
                            }
                            String relative = root.relativize(normalized).toString()
                                    .replace('\\', '/');
                            entries.add(new Entry(relative, normalized));
                        } catch (Exception e) {
                            log.warn("[EVAL-OUTCOME] failed to inspect workspace path {}: {}",
                                    path, e.getMessage());
                        }
                    });
        } catch (Exception e) {
            log.warn("[EVAL-OUTCOME] failed to walk workspace {}: {}", root, e.getMessage());
        }
        entries.sort(Comparator.comparing(e -> e.relativePath));
        List<OutcomeEvidence.FileEvidence> files = new ArrayList<>();
        for (Entry entry : entries) {
            try {
                long size = Files.size(entry.path);
                String sha256 = sha256(entry.path);
                String content = null;
                boolean truncated;
                if (size <= maxFileBytes && size <= remainingTotal) {
                    try {
                        content = Files.readString(entry.path, StandardCharsets.UTF_8);
                        remainingTotal -= size;
                        truncated = false;
                    } catch (Exception e) {
                        content = null;
                        truncated = true;
                    }
                } else {
                    truncated = true;
                }
                files.add(new OutcomeEvidence.FileEvidence(
                        entry.relativePath, size, sha256, content, truncated));
            } catch (Exception e) {
                log.warn("[EVAL-OUTCOME] failed to snapshot workspace file {}: {}",
                        entry.path, e.getMessage());
            }
        }
        return new OutcomeEvidence.WorkspaceEvidence(rootName, List.copyOf(files));
    }

    private static String sha256(Path path) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = Files.newInputStream(path)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) {
                digest.update(buffer, 0, read);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static String message(Exception e) {
        return e.getMessage() == null || e.getMessage().isBlank()
                ? e.getClass().getSimpleName() : e.getMessage();
    }

    private record Entry(String relativePath, Path path) {
    }
}
