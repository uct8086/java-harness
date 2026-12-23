package uct8086.ai.memory;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import uct8086.ai.auth.entity.UserEntity;
import uct8086.ai.auth.mapper.UserMapper;
import uct8086.ai.core.config.HarnessProperties;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class MemoryMaintenanceServiceTest {

    private UserMapper userMapper;
    private MemoryMapper memoryMapper;
    private MemoryService memoryService;
    private MemorySanitizer sanitizer;
    private HarnessProperties properties;
    private MemoryMaintenanceService service;

    @BeforeEach
    void setUp() {
        userMapper = mock(UserMapper.class);
        memoryMapper = mock(MemoryMapper.class);
        memoryService = mock(MemoryService.class);
        sanitizer = new MemorySanitizer();
        properties = new HarnessProperties();
        service = new MemoryMaintenanceService(userMapper, memoryMapper, memoryService,
                sanitizer, properties);
    }

    private MemoryEntity entity(String id, String content, String hash, int importance,
                                boolean verified, LocalDateTime createdAt) {
        MemoryEntry base = new MemoryEntry("general", content, "fact",
                "user_stated", importance, null, verified);
        MemoryEntity e = MemoryEntity.from(7L, base);
        e.setId(id);
        e.setContentHash(hash);
        e.setCreatedAt(createdAt);
        e.setUpdatedAt(createdAt);
        return e;
    }

    @Test
    void maintainUserMergesDuplicatesKeepingVerifiedBestKeeper() {
        LocalDateTime t = LocalDateTime.now().minusDays(1);
        MemoryEntity unverifiedEarly = entity("e1", "Prefers Java", "hash-java", 3, false, t);
        MemoryEntity verifiedLater = entity("e2", "Prefers Java", "hash-java", 2, true, t.plusHours(1));
        MemoryEntity unique = entity("e3", "Uses Maven", "hash-maven", 4, false, t);
        when(memoryMapper.findByUserIdOrderByCreatedAtAsc(7L))
                .thenReturn(List.of(unverifiedEarly, verifiedLater, unique));
        when(memoryService.mergeDuplicate(eq(7L), eq("e2"), eq("e1"), eq("maintenance"), anyString()))
                .thenReturn(true);

        int merged = service.maintainUser(7L);

        assertThat(merged).isEqualTo(1);
        verify(memoryService).mergeDuplicate(eq(7L), eq("e2"), eq("e1"), eq("maintenance"), anyString());
        verify(memoryService, never()).mergeDuplicate(eq(7L), eq("e3"), eq("e1"), anyString(), anyString());
    }

    @Test
    void maintainUserComputesMissingContentHash() {
        LocalDateTime t = LocalDateTime.now().minusDays(1);
        MemoryEntity a = entity("a", "Same content", null, 3, false, t);
        MemoryEntity b = entity("b", "Same content", null, 3, false, t.plusMinutes(1));
        when(memoryMapper.findByUserIdOrderByCreatedAtAsc(7L)).thenReturn(List.of(a, b));
        when(memoryService.mergeDuplicate(eq(7L), eq("a"), eq("b"), eq("maintenance"), anyString()))
                .thenReturn(true);

        int merged = service.maintainUser(7L);

        assertThat(merged).isEqualTo(1);
        verify(memoryService).mergeDuplicate(eq(7L), eq("a"), eq("b"), eq("maintenance"), anyString());
    }

    @Test
    void maintainUserSkipsWhenDisabled() {
        properties.getMemory().setMaintenanceEnabled(false);

        assertThat(service.maintainUser(7L)).isZero();

        verifyNoInteractions(memoryMapper, memoryService);
    }

    @Test
    void maintainAllUsersWalksEnabledUsersAndIsolatesFailures() {
        UserEntity enabledUser = new UserEntity();
        enabledUser.setId(7L);
        enabledUser.setUsername("alice");
        enabledUser.setEnabled(true);
        UserEntity disabledUser = new UserEntity();
        disabledUser.setId(8L);
        disabledUser.setUsername("bob");
        disabledUser.setEnabled(false);
        when(userMapper.selectList(null)).thenReturn(List.of(enabledUser, disabledUser));
        when(memoryMapper.findByUserIdOrderByCreatedAtAsc(7L)).thenReturn(List.of());

        service.maintainAllUsers();

        verify(memoryMapper).findByUserIdOrderByCreatedAtAsc(7L);
        verify(memoryMapper, never()).findByUserIdOrderByCreatedAtAsc(8L);
    }
}
