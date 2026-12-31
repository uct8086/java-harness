package uct8086.ai.memory.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import uct8086.ai.core.config.HarnessProperties;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import uct8086.ai.memory.merge.MemoryMergeAdvisor;
import uct8086.ai.memory.persistence.MemoryEntity;
import uct8086.ai.memory.persistence.MemoryHistoryEntity;
import uct8086.ai.memory.persistence.MemoryHistoryMapper;
import uct8086.ai.memory.persistence.MemoryMapper;
import uct8086.ai.memory.support.MemorySanitizer;

class MemoryDeletePermanentlyTest {

    private MemoryMapper memoryMapper;
    private MemoryHistoryMapper historyMapper;
    private MemoryVectorService vectorService;
    private MemoryService service;

    @BeforeEach
    void setUp() {
        memoryMapper = mock(MemoryMapper.class);
        historyMapper = mock(MemoryHistoryMapper.class);
        vectorService = mock(MemoryVectorService.class);
        service = new MemoryService(memoryMapper, historyMapper, vectorService,
                mock(MemoryMergeAdvisor.class),
                mock(MemorySanitizer.class), new ObjectMapper().findAndRegisterModules(),
                new HarnessProperties());
    }

    private static MemoryEntity entity(String id, Long userId) {
        MemoryEntity e = new MemoryEntity();
        e.setId(id);
        e.setUserId(userId);
        e.setCategory("fact");
        e.setContent("fixture content");
        e.setStatus("active");
        e.setCreatedAt(LocalDateTime.now());
        e.setUpdatedAt(LocalDateTime.now());
        return e;
    }

    @Test
    void deletesOwnedMemoryPermanentlyAndRemovesVector() {
        when(memoryMapper.selectById("m1")).thenReturn(entity("m1", 99L));
        when(memoryMapper.deleteById("m1")).thenReturn(1);

        assertThat(service.deletePermanently(99L, "m1", MemoryService.ACTOR_EVAL, "eval fixture cleanup"))
                .isTrue();

        verify(memoryMapper).deleteById("m1");
        verify(historyMapper).insert(any(MemoryHistoryEntity.class));
        verify(vectorService).delete(99L, "m1");
    }

    @Test
    void refusesToDeleteMemoryOwnedByAnotherUser() {
        when(memoryMapper.selectById("m1")).thenReturn(entity("m1", 7L));

        assertThat(service.deletePermanently(99L, "m1", MemoryService.ACTOR_EVAL, "x")).isFalse();

        verify(memoryMapper, never()).deleteById(anyString());
        verify(vectorService, never()).delete(any(), anyString());
    }

    @Test
    void missingMemoryReturnsFalse() {
        when(memoryMapper.selectById("gone")).thenReturn(null);
        assertThat(service.deletePermanently(99L, "gone", MemoryService.ACTOR_EVAL, "x")).isFalse();
        verify(memoryMapper, never()).deleteById(anyString());
    }
}
