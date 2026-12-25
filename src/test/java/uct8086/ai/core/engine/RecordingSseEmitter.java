package uct8086.ai.core.engine;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** In-memory SSE emitter used by engine tests to inspect named events. */
final class RecordingSseEmitter extends SseEmitter {

    private static final ObjectMapper MAPPER = JsonMapper.builder().findAndAddModules().build();

    record CapturedEvent(String name, String data) {
    }

    final List<CapturedEvent> events = new CopyOnWriteArrayList<>();
    final CountDownLatch completed = new CountDownLatch(1);
    volatile Throwable error;
    volatile boolean normalCompletion;

    @Override
    public void send(SseEventBuilder builder) throws IOException {
        String name = null;
        String data = null;
        for (ResponseBodyEmitter.DataWithMediaType entry : builder.build()) {
            Object value = entry.getData();
            if (value instanceof String text) {
                for (String line : text.split("\n")) {
                    if (line.startsWith("event:")) {
                        name = line.substring("event:".length()).trim();
                    } else if (line.startsWith("data:")) {
                        data = line.substring("data:".length());
                    }
                }
            } else if (value != null) {
                try {
                    data = MAPPER.writeValueAsString(value);
                } catch (Exception e) {
                    throw new IOException(e);
                }
            }
        }
        events.add(new CapturedEvent(name, data));
    }

    @Override
    public void send(Object object) {
        events.add(new CapturedEvent(null, String.valueOf(object)));
    }

    @Override
    public void complete() {
        normalCompletion = true;
        completed.countDown();
    }

    @Override
    public void completeWithError(Throwable ex) {
        error = ex;
        completed.countDown();
    }

    boolean await(long timeout, TimeUnit unit) throws InterruptedException {
        return completed.await(timeout, unit);
    }

    List<String> names() {
        return events.stream().map(CapturedEvent::name).toList();
    }

    CapturedEvent event(String name) {
        return events.stream()
                .filter(e -> name.equals(e.name()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("missing event: " + name));
    }

    List<CapturedEvent> events(String name) {
        return events.stream().filter(e -> name.equals(e.name())).toList();
    }
}
