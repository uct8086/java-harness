package uct8086.ai.coordinator.registry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class SubagentRegistryTest {

    private final InMemorySubagentRegistry registry = new InMemorySubagentRegistry();

    @Test
    void reserveRejectsRunningDuplicateAndAllowsReuseAfterTerminal() {
        SubagentRegistry.SubagentState first = registry.reserve(7L, "researcher", "role",
                "task-1", 1, "main");
        assertThat(first.status()).isEqualTo(SubagentRegistry.Status.RUNNING);
        assertThat(first.depth()).isEqualTo(1);
        assertThat(first.parentName()).isEqualTo("main");
        assertThat(first.task()).isEqualTo("task-1");
        assertThat(first.createdAtMillis()).isGreaterThan(0L);

        assertThatThrownBy(() -> registry.reserve(7L, "researcher", "role", "task-2", 1, "main"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("already running");

        registry.bindSession(first, "session-1");
        assertThat(registry.get(7L, "researcher")).get()
                .extracting(SubagentRegistry.SubagentState::sessionId).isEqualTo("session-1");

        assertThat(registry.markCompleted(first, "done")).isTrue();
        assertThat(first.status()).isEqualTo(SubagentRegistry.Status.COMPLETED);
        assertThat(first.lastResponse()).isEqualTo("done");

        // terminal entries can be re-spawned under the same name with a fresh token
        SubagentRegistry.SubagentState second = registry.reserve(7L, "researcher", "role",
                "task-2", 1, "main");
        assertThat(second.status()).isEqualTo(SubagentRegistry.Status.RUNNING);
        assertThat(second.token()).isNotEqualTo(first.token());
        assertThat(registry.list(7L)).hasSize(1);
    }

    @Test
    void metaAndStatesAreIsolatedPerUser() {
        SubagentRegistry.SubagentState a = registry.register(7L, "worker", "role-a", "s-a");
        SubagentRegistry.SubagentState b = registry.register(8L, "worker", "role-b", "s-b");
        registry.markCompleted(a, "A");
        registry.markFailed(b, "B");

        assertThat(registry.get(7L, "worker")).get()
                .extracting(SubagentRegistry.SubagentState::status)
                .isEqualTo(SubagentRegistry.Status.COMPLETED);
        assertThat(registry.get(8L, "worker")).get()
                .extracting(SubagentRegistry.SubagentState::status)
                .isEqualTo(SubagentRegistry.Status.FAILED);
        assertThat(registry.get(9L, "worker")).isEqualTo(Optional.empty());
        assertThat(registry.list(9L)).isEmpty();
        assertThat(registry.get(7L, "worker").get().sessionId()).isEqualTo("s-a");
    }

    @Test
    void stoppedIsTerminalAndDiscardsLateResultsAndCancelsFuture() {
        SubagentRegistry.SubagentState state = registry.reserve(7L, "worker", "role",
                "task", 1, "main");
        FakeFuture future = new FakeFuture();
        registry.attachFuture(state, future);

        registry.markStopped(state);

        assertThat(state.status()).isEqualTo(SubagentRegistry.Status.STOPPED);
        assertThat(future.cancelled.get()).isTrue();
        assertThat(registry.markCompleted(state, "late success")).isFalse();
        assertThat(registry.markFailed(state, "late failure")).isFalse();
        assertThat(state.status()).isEqualTo(SubagentRegistry.Status.STOPPED);
        assertThat(state.lastResponse()).isNull();
        assertThat(registry.backendMode()).isEqualTo("memory");
    }

    @Test
    void nameBasedMarkHelpersWork() {
        registry.reserve(7L, "a", "role", "task", 1, "main");
        assertThat(registry.markCompleted(7L, "a", "ok")).isTrue();
        assertThat(registry.get(7L, "a").get().status())
                .isEqualTo(SubagentRegistry.Status.COMPLETED);
        registry.reserve(7L, "b", "role", "task", 1, "main");
        assertThat(registry.markFailed(7L, "b", "boom")).isTrue();
        assertThat(registry.get(7L, "b").get().status())
                .isEqualTo(SubagentRegistry.Status.FAILED);
        registry.reserve(7L, "c", "role", "task", 1, "main");
        registry.markStopped(7L, "c");
        assertThat(registry.get(7L, "c").get().status())
                .isEqualTo(SubagentRegistry.Status.STOPPED);
    }

    static final class FakeFuture implements Future<Object> {
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        volatile boolean done;

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            cancelled.set(true);
            done = true;
            return true;
        }

        @Override
        public boolean isCancelled() {
            return cancelled.get();
        }

        @Override
        public boolean isDone() {
            return done;
        }

        @Override
        public Object get() throws InterruptedException, ExecutionException {
            if (cancelled.get()) {
                throw new CancellationException();
            }
            return "done";
        }

        @Override
        public Object get(long timeout, TimeUnit unit)
                throws InterruptedException, ExecutionException, java.util.concurrent.TimeoutException {
            return get();
        }
    }
}
