package uct8086.ai.observability;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import uct8086.ai.core.config.HarnessProperties;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class TraceRecorderTest {

    private TraceEventMapper mapper;
    private HarnessProperties properties;
    private ObjectMapper objectMapper;
    private DefaultTraceRecorder recorder;

    @BeforeEach
    void setUp() {
        mapper = mock(TraceEventMapper.class);
        properties = new HarnessProperties();
        objectMapper = new ObjectMapper();
        recorder = new DefaultTraceRecorder(mapper, properties, objectMapper);
    }

    @Test
    void startTraceNormalizesOrGeneratesTraceId() {
        TraceContext provided = recorder.startTrace("  my-trace/123\n ", 7L, "s1");
        assertThat(provided.traceId()).isEqualTo("my-trace_123");
        assertThat(provided.userId()).isEqualTo(7L);
        assertThat(provided.sessionId()).isEqualTo("s1");
        assertThat(provided.spanId()).isNotBlank();

        TraceContext generated = recorder.startTrace("   ", null, null);
        assertThat(generated.traceId()).hasSize(36);
        assertThat(generated.spanId()).isNotBlank();

        TraceContext truncated = recorder.startTrace("x".repeat(100), 1L, null);
        assertThat(truncated.traceId()).hasSize(64);
    }

    @Test
    void recordPersistsEventWithCurrentContextAndAttributes() {
        TraceContext ctx = new TraceContext("trace-1", 7L, "s1", "root-span");
        TraceContextHolder.start(ctx);
        try {
            recorder.record("rag_route", "router", "ok", 12L,
                    Map.of("route", "classic", "query", "hello", "score", 0.5));
        } finally {
            TraceContextHolder.clear();
        }

        ArgumentCaptor<TraceEventEntity> captor = ArgumentCaptor.forClass(TraceEventEntity.class);
        verify(mapper).insert(captor.capture());
        TraceEventEntity entity = captor.getValue();
        assertThat(entity.getTraceId()).isEqualTo("trace-1");
        assertThat(entity.getSpanId()).isNotBlank().isNotEqualTo("root-span");
        assertThat(entity.getParentSpanId()).isEqualTo("root-span");
        assertThat(entity.getUserId()).isEqualTo(7L);
        assertThat(entity.getSessionId()).isEqualTo("s1");
        assertThat(entity.getStage()).isEqualTo("rag_route");
        assertThat(entity.getName()).isEqualTo("router");
        assertThat(entity.getStatus()).isEqualTo("ok");
        assertThat(entity.getDurationMs()).isEqualTo(12L);
        assertThat(entity.getCreatedAt()).isNotNull();
        assertThat(entity.getAttributesJson())
                .contains("\"route\":\"classic\"")
                .contains("\"query\":\"hello\"")
                .contains("\"score\":0.5");
    }

    @Test
    void recordWithExplicitContextAndCompleteTraceUsesGivenFields() {
        TraceContext ctx = new TraceContext("trace-2", 8L, "s2", "root-2");

        recorder.record(ctx, "llm_call", "chat", "error", 5L, Map.of("error", "boom"));
        recorder.completeTrace(ctx, "error", 20L, Map.of("error", "boom", "status", "error"));

        ArgumentCaptor<TraceEventEntity> captor = ArgumentCaptor.forClass(TraceEventEntity.class);
        verify(mapper, org.mockito.Mockito.times(2)).insert(captor.capture());
        TraceEventEntity first = captor.getAllValues().get(0);
        assertThat(first.getTraceId()).isEqualTo("trace-2");
        assertThat(first.getUserId()).isEqualTo(8L);
        assertThat(first.getStage()).isEqualTo("llm_call");
        assertThat(first.getStatus()).isEqualTo("error");
        assertThat(first.getAttributesJson()).contains("\"error\":\"boom\"");

        TraceEventEntity second = captor.getAllValues().get(1);
        assertThat(second.getStage()).isEqualTo("request.complete");
        assertThat(second.getName()).isEqualTo("agent.request");
        assertThat(second.getStatus()).isEqualTo("error");
        assertThat(second.getDurationMs()).isEqualTo(20L);
    }

    @Test
    void attributesAreTruncatedAndContentCanBeDisabled() throws Exception {
        properties.getObservability().setAttrMaxChars(50);
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("longText", "a".repeat(120));
        attrs.put("nested", Map.of("value", "b".repeat(80)));
        attrs.put("list", List.of("c".repeat(80), 3));
        attrs.put("count", 2);

        recorder.record(new TraceContext("t1", 7L, "s1", "sp"), "rag_retrieve", "retrieve",
                "ok", 3L, attrs);

        ArgumentCaptor<TraceEventEntity> captor = ArgumentCaptor.forClass(TraceEventEntity.class);
        verify(mapper).insert(captor.capture());
        Map<String, Object> parsed = objectMapper.readValue(
                captor.getValue().getAttributesJson(), Map.class);
        assertThat((String) parsed.get("longText")).hasSize(50).endsWith("…");
        assertThat(((Map<?, ?>) parsed.get("nested")).get("value").toString()).hasSize(50);
        @SuppressWarnings("unchecked")
        List<Object> list = (List<Object>) parsed.get("list");
        assertThat((String) list.get(0)).hasSize(50).endsWith("…");
        assertThat(list.get(1)).isEqualTo(3);
        assertThat(parsed.get("count")).isEqualTo(2);

        properties.getObservability().setCaptureContent(false);
        Map<String, Object> contentAttrs = new LinkedHashMap<>();
        contentAttrs.put("query", "secret query");
        contentAttrs.put("rawQuery", "raw");
        contentAttrs.put("resolvedQuery", "resolved");
        contentAttrs.put("answerPreview", "answer");
        contentAttrs.put("content", "doc body");
        contentAttrs.put("route", "classic");
        recorder.record(new TraceContext("t2", 7L, "s1", "sp"), "rag_route", "router",
                "ok", 1L, contentAttrs);

        ArgumentCaptor<TraceEventEntity> captor2 = ArgumentCaptor.forClass(TraceEventEntity.class);
        verify(mapper, org.mockito.Mockito.times(2)).insert(captor2.capture());
        String json = captor2.getAllValues().get(1).getAttributesJson();
        assertThat(json)
                .contains("\"route\":\"classic\"")
                .doesNotContain("secret query", "rawQuery", "resolvedQuery",
                        "answerPreview", "doc body");
    }

    @Test
    void disabledSwitchesSkipDatabaseButStartTraceStillWorks() {
        properties.getObservability().setEnabled(false);
        assertThat(recorder.isEnabled()).isFalse();
        recorder.record("rag_route", "router", "ok", 1L, Map.of("route", "classic"));
        verifyNoInteractions(mapper);
        assertThat(recorder.startTrace(null, 7L, null)).isNotNull();

        properties.getObservability().setEnabled(true);
        properties.getObservability().setDbEnabled(false);
        recorder.record("rag_route", "router", "ok", 1L, Map.of("route", "classic"));
        verifyNoInteractions(mapper);
    }

    @Test
    void databaseFailureIsSwallowedAndQueriesDegrade() {
        when(mapper.insert(any(TraceEventEntity.class))).thenThrow(new RuntimeException("db down"));
        assertThatCode(() -> recorder.record("knowledge_ingest", "ingest", "ok", 1L,
                Map.of("documentId", "d1"))).doesNotThrowAnyException();
        verify(mapper).insert(any(TraceEventEntity.class));

        when(mapper.findByTraceIdOrderByIdAsc("t1")).thenThrow(new RuntimeException("db down"));
        assertThat(recorder.findByTraceId("t1")).isEmpty();
        when(mapper.findBySessionIdOrderByCreatedAtDesc(eq("s1"), anyInt()))
                .thenThrow(new RuntimeException("db down"));
        assertThat(recorder.findBySessionId("s1", 10)).isEmpty();
        assertThat(recorder.findByTraceId("  ")).isEmpty();
        assertThat(recorder.findBySessionId(null, 10)).isEmpty();
    }

    @Test
    void queriesDelegateAndClampLimit() {
        TraceEventEntity e = new TraceEventEntity();
        e.setId(1L);
        e.setTraceId("t1");
        e.setStage("rag_retrieve");
        e.setCreatedAt(LocalDateTime.now());
        TraceEventEntity e2 = new TraceEventEntity();
        e2.setId(2L);
        e2.setSessionId("s1");
        when(mapper.findByTraceIdOrderByIdAsc("t1")).thenReturn(List.of(e));
        when(mapper.findBySessionIdOrderByCreatedAtDesc("s1", 500)).thenReturn(List.of(e2));

        assertThat(recorder.findByTraceId("t1")).containsExactly(e);
        assertThat(recorder.findBySessionId("s1", 9999)).containsExactly(e2);
        verify(mapper).findBySessionIdOrderByCreatedAtDesc("s1", 500);
        verify(mapper, never()).findBySessionIdOrderByCreatedAtDesc("s1", 9999);
    }
}
