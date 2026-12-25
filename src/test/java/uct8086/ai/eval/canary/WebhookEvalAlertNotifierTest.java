package uct8086.ai.eval.canary;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import uct8086.ai.core.config.HarnessProperties;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class WebhookEvalAlertNotifierTest {

    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private HttpServer server;
    private ExecutorService serverExecutor;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
        if (serverExecutor != null) {
            serverExecutor.shutdownNow();
            serverExecutor = null;
        }
    }

    private HarnessProperties properties(String url, String format) {
        HarnessProperties properties = new HarnessProperties();
        properties.getEval().getCanary().setAlertWebhookUrl(url);
        properties.getEval().getCanary().setAlertFormat(format);
        return properties;
    }

    private CanaryAlertPayload samplePayload() {
        return new CanaryAlertPayload(
                "smoke-compliance", "run-1", "[CANARY] smoke-compliance 2026-01-02T03:04:05Z",
                "SCHEDULE", false, 0.5, 0.4, 0.3, 0.8, 1, "base-1", true,
                List.of("min_coverage: 0.8 < 1.0", "pass@1 dropped"),
                "2026-01-02T03:04:05Z", "https://eval.example.test/#/eval?run=run-1");
    }

    private String startServer(int status, String responseBody,
                               AtomicReference<RecordedRequest> captured) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serverExecutor = Executors.newCachedThreadPool();
        server.setExecutor(serverExecutor);
        server.createContext("/hook", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (captured != null) {
                captured.set(new RecordedRequest(exchange.getRequestMethod(),
                        exchange.getRequestURI().toString(),
                        exchange.getRequestHeaders().getFirst("Content-Type"),
                        exchange.getRequestHeaders().getFirst("User-Agent"),
                        body));
            }
            byte[] bytes = responseBody == null ? new byte[0]
                    : responseBody.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
            if (bytes.length > 0) {
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(bytes);
                }
            }
            exchange.close();
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/hook";
    }

    private record RecordedRequest(String method, String path, String contentType,
                                   String userAgent, String body) {
    }

    @Test
    void blankUrlReturnsDisabledWithoutRequest() {
        WebhookEvalAlertNotifier notifier = new WebhookEvalAlertNotifier(
                properties("  ", "json"), mapper);

        AlertSendResult result = notifier.send(samplePayload());

        assertThat(result.status()).isEqualTo(AlertSendResult.DISABLED);
        assertThat(result.error()).isNull();
        assertThat(notifier.send(null).status()).isEqualTo(AlertSendResult.FAILED);
    }

    @Test
    void jsonFormatPostsStructuredPayloadWithHeadersAndReturnsSentOn2xx() throws Exception {
        AtomicReference<RecordedRequest> captured = new AtomicReference<>();
        String url = startServer(200, "ok", captured);
        WebhookEvalAlertNotifier notifier = new WebhookEvalAlertNotifier(
                properties(url, "json"), mapper);

        AlertSendResult result = notifier.send(samplePayload());

        assertThat(result.status()).isEqualTo(AlertSendResult.SENT);
        assertThat(result.error()).isNull();
        RecordedRequest request = captured.get();
        assertThat(request).isNotNull();
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.path()).isEqualTo("/hook");
        assertThat(request.contentType()).startsWith("application/json");
        assertThat(request.userAgent()).isEqualTo("java-harness-eval-canary");

        JsonNode json = mapper.readTree(request.body());
        assertThat(json.get("suiteId").asText()).isEqualTo("smoke-compliance");
        assertThat(json.get("runId").asText()).isEqualTo("run-1");
        assertThat(json.get("runName").asText()).startsWith("[CANARY]");
        assertThat(json.get("triggeredBy").asText()).isEqualTo("SCHEDULE");
        assertThat(json.get("gatePassed").asBoolean()).isFalse();
        assertThat(json.get("passAt1").asDouble()).isEqualTo(0.5);
        assertThat(json.get("passAtK").asDouble()).isEqualTo(0.4);
        assertThat(json.get("passAtHatK").asDouble()).isEqualTo(0.3);
        assertThat(json.get("coverage").asDouble()).isEqualTo(0.8);
        assertThat(json.get("safetyViolations").asInt()).isEqualTo(1);
        assertThat(json.get("baselineRunId").asText()).isEqualTo("base-1");
        assertThat(json.get("baselineRegression").asBoolean()).isTrue();
        assertThat(json.get("alertReasons")).hasSize(2);
        assertThat(json.get("alertReasons").get(0).asText()).isEqualTo("min_coverage: 0.8 < 1.0");
        assertThat(json.get("timestamp").asText()).isEqualTo("2026-01-02T03:04:05Z");
        assertThat(json.get("dashboardUrl").asText())
                .isEqualTo("https://eval.example.test/#/eval?run=run-1");
    }

    @Test
    void slackFormatPostsTextSummary() throws Exception {
        AtomicReference<RecordedRequest> captured = new AtomicReference<>();
        String url = startServer(200, "ok", captured);
        WebhookEvalAlertNotifier notifier = new WebhookEvalAlertNotifier(
                properties(url, "slack"), mapper);

        AlertSendResult result = notifier.send(samplePayload());

        assertThat(result.status()).isEqualTo(AlertSendResult.SENT);
        JsonNode json = mapper.readTree(captured.get().body());
        assertThat(json.has("text")).isTrue();
        assertThat(json.size()).isEqualTo(1);
        String text = json.get("text").asText();
        assertThat(text).contains("[EVAL-CANARY] smoke-compliance")
                .contains("run=run-1")
                .contains("trigger=SCHEDULE")
                .contains("reasons: min_coverage: 0.8 < 1.0, pass@1 dropped")
                .contains("dashboard: https://eval.example.test/#/eval?run=run-1");
    }

    @Test
    void non2xxReturnsFailedWithTruncatedRedactedError() throws Exception {
        AtomicReference<String> urlRef = new AtomicReference<>();
        AtomicReference<RecordedRequest> captured = new AtomicReference<>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serverExecutor = Executors.newCachedThreadPool();
        server.setExecutor(serverExecutor);
        server.createContext("/hook", exchange -> {
            String url = urlRef.get();
            String body = "upstream failed at " + url + " " + "x".repeat(600);
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(500, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
            exchange.close();
        });
        server.start();
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/hook?token=super-secret";
        urlRef.set(url);
        WebhookEvalAlertNotifier notifier = new WebhookEvalAlertNotifier(
                properties(url, "json"), mapper);

        AlertSendResult result = notifier.send(samplePayload());

        assertThat(result.status()).isEqualTo(AlertSendResult.FAILED);
        assertThat(result.error()).startsWith("HTTP 500: ").contains("<webhook-url>");
        assertThat(result.error()).doesNotContain("super-secret").doesNotContain(url);
        assertThat(result.error().length()).isLessThanOrEqualTo(AlertSendResult.MAX_ERROR_CHARS);
    }

    @Test
    void timeoutReturnsFailedInsteadOfThrowing() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serverExecutor = Executors.newCachedThreadPool();
        server.setExecutor(serverExecutor);
        server.createContext("/hook", exchange -> {
            try {
                Thread.sleep(1500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            try {
                exchange.sendResponseHeaders(200, -1);
            } catch (IOException ignored) {
                // client already timed out and closed the connection
            }
            exchange.close();
        });
        server.start();
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/hook";
        HarnessProperties props = properties(url, "json");
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2)).build();
        WebhookEvalAlertNotifier notifier = new WebhookEvalAlertNotifier(
                props, mapper, client, Duration.ofMillis(150));

        long start = System.nanoTime();
        AlertSendResult result = notifier.send(samplePayload());
        long elapsedMs = (System.nanoTime() - start) / 1_000_000L;

        assertThat(result.status()).isEqualTo(AlertSendResult.FAILED);
        assertThat(result.error()).isNotBlank();
        assertThat(elapsedMs).isLessThan(1400);
    }

    @Test
    void alertSendResultNormalizesUnknownStatusAndTruncatesError() {
        AlertSendResult invalid = new AlertSendResult("WEIRD", "oops");
        assertThat(invalid.status()).isEqualTo(AlertSendResult.FAILED);
        assertThat(invalid.error()).contains("WEIRD");

        AlertSendResult longError = AlertSendResult.failed("e".repeat(800));
        assertThat(longError.error()).hasSize(AlertSendResult.MAX_ERROR_CHARS);
        assertThat(AlertSendResult.failed(" ").error()).isNotBlank();
        assertThat(AlertSendResult.sent().isSent()).isTrue();
        assertThat(AlertSendResult.disabled().status()).isEqualTo(AlertSendResult.DISABLED);
    }
}
