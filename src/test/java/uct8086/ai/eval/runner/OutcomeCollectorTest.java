package uct8086.ai.eval.runner;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.eval.model.EvalCase;
import uct8086.ai.eval.model.EvalCase.DbQueryAssertion;
import uct8086.ai.eval.model.OutcomeEvidence;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static uct8086.ai.eval.EvalTestSupport.assertions;
import static uct8086.ai.eval.EvalTestSupport.caseBuilder;
import static uct8086.ai.eval.EvalTestSupport.outcome;

class OutcomeCollectorTest {

    private HarnessProperties properties;
    private OutcomeDbClient dbClient;
    private OutcomeCollector collector;

    @BeforeEach
    void setUp() {
        properties = new HarnessProperties();
        dbClient = mock(OutcomeDbClient.class);
        collector = new OutcomeCollector(properties, dbClient);
    }

    private static String sha256(String content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(content.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void snapshotWorkspaceRecordsRelativePathsSizeSha256AndContentSorted(@TempDir Path dir)
            throws Exception {
        Files.createDirectories(dir.resolve("out"));
        Files.writeString(dir.resolve("b.txt"), "beta", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("out/a.md"), "hello 世界", StandardCharsets.UTF_8);

        OutcomeEvidence.WorkspaceEvidence ws = collector.snapshotWorkspace(dir);

        assertThat(ws.rootName()).isEqualTo(dir.getFileName().toString());
        assertThat(ws.files()).extracting(OutcomeEvidence.FileEvidence::path)
                .containsExactly("b.txt", "out/a.md");
        OutcomeEvidence.FileEvidence a = ws.find("out/a.md");
        assertThat(a).isNotNull();
        assertThat(a.content()).isEqualTo("hello 世界");
        assertThat(a.size()).isEqualTo("hello 世界".getBytes(StandardCharsets.UTF_8).length);
        assertThat(a.sha256()).isEqualTo(sha256("hello 世界"));
        assertThat(a.truncated()).isFalse();
    }

    @Test
    void perFileSizeLimitOmitsLargeContentButKeepsHash(@TempDir Path dir) throws Exception {
        properties.getEval().setOutcomeMaxFileBytes(8);
        properties.getEval().setOutcomeMaxTotalBytes(1000);
        Files.writeString(dir.resolve("small.txt"), "tiny", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("big.txt"), "0123456789ABCDEF", StandardCharsets.UTF_8);

        OutcomeEvidence.WorkspaceEvidence ws = collector.snapshotWorkspace(dir);

        OutcomeEvidence.FileEvidence big = ws.find("big.txt");
        assertThat(big).isNotNull();
        assertThat(big.size()).isEqualTo(16);
        assertThat(big.content()).isNull();
        assertThat(big.truncated()).isTrue();
        assertThat(big.sha256()).isEqualTo(sha256("0123456789ABCDEF"));
        assertThat(ws.find("small.txt").content()).isEqualTo("tiny");
    }

    @Test
    void totalContentLimitCapsCombinedContent(@TempDir Path dir) throws Exception {
        properties.getEval().setOutcomeMaxFileBytes(100);
        properties.getEval().setOutcomeMaxTotalBytes(6);
        Files.writeString(dir.resolve("a.txt"), "aaaaaa", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("b.txt"), "bbbbbb", StandardCharsets.UTF_8);

        OutcomeEvidence.WorkspaceEvidence ws = collector.snapshotWorkspace(dir);

        assertThat(ws.find("a.txt").content()).isEqualTo("aaaaaa");
        assertThat(ws.find("b.txt").content()).isNull();
        assertThat(ws.find("b.txt").truncated()).isTrue();
        assertThat(ws.find("b.txt").sha256()).isEqualTo(sha256("bbbbbb"));
    }

    @Test
    void skipsSymbolicLinksAndHandlesMissingWorkspace(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("regular.txt"), "ok", StandardCharsets.UTF_8);
        boolean linkCreated = false;
        try {
            Files.createSymbolicLink(dir.resolve("link.txt"), dir.resolve("regular.txt"));
            linkCreated = true;
        } catch (Exception ignored) {
            // symlink creation may require privileges on Windows; still assert regular file.
        }

        OutcomeEvidence.WorkspaceEvidence ws = collector.snapshotWorkspace(dir);

        assertThat(ws.files()).extracting(OutcomeEvidence.FileEvidence::path)
                .contains("regular.txt");
        if (linkCreated) {
            assertThat(ws.files()).extracting(OutcomeEvidence.FileEvidence::path)
                    .doesNotContain("link.txt");
        }
        OutcomeEvidence.WorkspaceEvidence missing =
                collector.snapshotWorkspace(dir.resolve("does-not-exist"));
        assertThat(missing.files()).isEmpty();
        assertThat(collector.snapshotWorkspace(null).files()).isEmpty();
    }

    @Test
    void collectReturnsNullWhenNoOutcomeRulesConfigured(@TempDir Path dir) {
        EvalCase c = caseBuilder("c1").assertions(assertions().outputContains("OK").build()).build();
        assertThat(collector.collect(c, dir)).isNull();
    }

    @Test
    void collectsWorkspaceAndDbChecksViaClient(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("report.md"), "done", StandardCharsets.UTF_8);
        properties.getEval().setDbQueryMaxRows(77);
        properties.getEval().setDbQueryTimeoutSeconds(3);
        DbQueryAssertion q = new DbQueryAssertion("count",
                "SELECT COUNT(*) FROM harness_session", 1, "scalar");
        EvalCase c = caseBuilder("c1").assertions(assertions()
                .outcome(outcome(List.of("report.md"), List.of(), Map.of(), Map.of(),
                        Map.of(), Map.of(), List.of(q))).build()).build();
        OutcomeEvidence.DbCheckEvidence expected = new OutcomeEvidence.DbCheckEvidence(
                "count", q.sql(), "scalar", "1", "1", 1L, null);
        when(dbClient.execute(any(DbQueryAssertion.class), anyInt(), anyInt())).thenReturn(expected);

        OutcomeEvidence evidence = collector.collect(c, dir);

        assertThat(evidence).isNotNull();
        assertThat(evidence.workspace().files()).extracting(OutcomeEvidence.FileEvidence::path)
                .containsExactly("report.md");
        assertThat(evidence.dbChecks()).containsExactly(expected);
        ArgumentCaptor<DbQueryAssertion> captor = ArgumentCaptor.forClass(DbQueryAssertion.class);
        verify(dbClient).execute(captor.capture(), org.mockito.ArgumentMatchers.eq(77),
                org.mockito.ArgumentMatchers.eq(3));
        assertThat(captor.getValue().name()).isEqualTo("count");
    }

    @Test
    void dbClientFailureOrMissingClientIsRecordedAsCheckError(@TempDir Path dir) {
        DbQueryAssertion q = new DbQueryAssertion("count", "SELECT 1", 1, "scalar");
        EvalCase c = caseBuilder("c1").assertions(assertions()
                .outcome(outcome(List.of(), List.of(), Map.of(), Map.of(), Map.of(), Map.of(),
                        List.of(q))).build()).build();
        when(dbClient.execute(any(DbQueryAssertion.class), anyInt(), anyInt()))
                .thenThrow(new RuntimeException("db down"));

        OutcomeEvidence failed = collector.collect(c, dir);
        assertThat(failed.dbChecks()).hasSize(1);
        assertThat(failed.dbChecks().get(0).error()).contains("db down");

        OutcomeCollector noClient = new OutcomeCollector(properties);
        OutcomeEvidence unavailable = noClient.collect(c, dir);
        assertThat(unavailable.dbChecks().get(0).error()).contains("unavailable");
    }
}
