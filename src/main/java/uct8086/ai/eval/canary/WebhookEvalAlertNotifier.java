package uct8086.ai.eval.canary;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import uct8086.ai.core.config.HarnessProperties;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;

/**
 * HTTP webhook notifier for canary alerts. Uses the JDK {@link HttpClient} with a 5s
 * timeout and never throws into the scheduler: a missing URL maps to
 * {@code DISABLED}, 2xx to {@code SENT}, and any non-2xx/timeout/exception to
 * {@code FAILED} with a truncated, URL-redacted error string.
 *
 * <p>Logs only contain run ids, HTTP status codes and exception class names — never the
 * webhook URL or payload content (URLs may embed secret tokens).
 */
@Component
public class WebhookEvalAlertNotifier implements EvalAlertNotifier {

    private static final Logger log = LoggerFactory.getLogger(WebhookEvalAlertNotifier.class);
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(5);

    private final HarnessProperties properties;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final Duration requestTimeout;

    @Autowired
    public WebhookEvalAlertNotifier(HarnessProperties properties, ObjectMapper objectMapper) {
        this(properties, objectMapper,
                HttpClient.newBuilder().connectTimeout(DEFAULT_TIMEOUT).build(),
                DEFAULT_TIMEOUT);
    }

    /** Constructor for tests (inject a custom timeout to exercise slow webhooks quickly). */
    public WebhookEvalAlertNotifier(HarnessProperties properties, ObjectMapper objectMapper,
                                    HttpClient httpClient, Duration requestTimeout) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.httpClient = httpClient;
        this.requestTimeout = requestTimeout == null ? DEFAULT_TIMEOUT : requestTimeout;
    }

    @Override
    public AlertSendResult send(CanaryAlertPayload payload) {
        String url = null;
        try {
            if (payload == null) {
                return AlertSendResult.failed("payload is null");
            }
            HarnessProperties.Eval.Canary canary = properties.getEval().getCanary();
            url = canary.getAlertWebhookUrl();
            if (url == null || url.isBlank()) {
                log.info("[EVAL-CANARY] webhook disabled (alert-webhook-url is empty) runId={}",
                        payload.runId());
                return AlertSendResult.disabled();
            }
            String trimmedUrl = url.trim();
            String format = canary.getAlertFormat() == null ? "json"
                    : canary.getAlertFormat().trim().toLowerCase(Locale.ROOT);
            String body;
            if ("slack".equals(format)) {
                body = objectMapper.writeValueAsString(
                        Map.of("text", CanaryAlertSupport.slackText(payload)));
            } else {
                if (!"json".equals(format)) {
                    log.warn("[EVAL-CANARY] unknown alert-format '{}', falling back to json", format);
                }
                body = objectMapper.writeValueAsString(payload);
            }
            HttpRequest request = HttpRequest.newBuilder(URI.create(trimmedUrl))
                    .timeout(requestTimeout)
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .header("User-Agent", "java-harness-eval-canary")
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response = httpClient.send(request,
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            int code = response.statusCode();
            if (code >= 200 && code < 300) {
                log.info("[EVAL-CANARY] webhook sent runId={} httpStatus={}", payload.runId(), code);
                return AlertSendResult.sent();
            }
            String error = "HTTP " + code
                    + (response.body() == null || response.body().isBlank()
                    ? "" : ": " + response.body());
            log.warn("[EVAL-CANARY] webhook failed runId={} httpStatus={}", payload.runId(), code);
            return AlertSendResult.failed(sanitize(error, trimmedUrl));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("[EVAL-CANARY] webhook interrupted");
            return AlertSendResult.failed("interrupted");
        } catch (Exception e) {
            log.warn("[EVAL-CANARY] webhook error runId={} type={}",
                    payload == null ? null : payload.runId(), e.getClass().getSimpleName());
            String message = e.getMessage() == null ? "" : e.getMessage();
            return AlertSendResult.failed(sanitize(e.getClass().getSimpleName()
                    + (message.isBlank() ? "" : ": " + message), url));
        }
    }

    private static String sanitize(String text, String url) {
        String value = text == null ? "webhook failed" : text;
        if (url != null && !url.isBlank()) {
            value = value.replace(url.trim(), "<webhook-url>");
        }
        return AlertSendResult.truncate(value, AlertSendResult.MAX_ERROR_CHARS);
    }
}
