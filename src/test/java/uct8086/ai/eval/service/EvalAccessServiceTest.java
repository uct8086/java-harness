package uct8086.ai.eval.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import uct8086.ai.auth.entity.AuthUserPrincipal;
import uct8086.ai.auth.entity.UserEntity;
import uct8086.ai.auth.mapper.UserMapper;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.eval.model.EvalError;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EvalAccessServiceTest {

    private HarnessProperties properties;
    private UserMapper userMapper;
    private EvalAccessService service;

    @BeforeEach
    void setUp() {
        properties = new HarnessProperties();
        userMapper = mock(UserMapper.class);
        service = new EvalAccessService(properties, userMapper);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void canEvaluateChecksAllowListCaseInsensitivelyAndTrims() {
        assertThat(service.canEvaluate("mofete")).isTrue();
        assertThat(service.canEvaluate("  MOFETE ")).isTrue();
        assertThat(service.canEvaluate("admin")).isFalse();
        assertThat(service.canEvaluate("Cruise")).isFalse();
        assertThat(service.canEvaluate("unknown")).isFalse();
        assertThat(service.canEvaluate(null)).isFalse();
        assertThat(service.canEvaluate("   ")).isFalse();
    }

    @Test
    void canEvaluateUsesConfiguredAllowedUsernames() {
        properties.getEval().setAllowedUsernames(List.of("mofete", " eval-bot "));
        assertThat(service.canEvaluate("eval-bot")).isTrue();
        assertThat(service.canEvaluate("EVAL-BOT")).isTrue();
        assertThat(service.canEvaluate("admin")).isFalse();
    }

    @Test
    void requireAccessRejectsNonEvaluatorAndMissingPrincipal() {
        SecurityContextHolder.clearContext();
        assertThatThrownBy(() -> service.requireAccess())
                .isInstanceOf(IllegalStateException.class);

        setPrincipal("admin");
        assertThatThrownBy(() -> service.requireAccess())
                .isInstanceOf(EvalError.Forbidden.class)
                .hasMessageContaining("仅评测专用用户");

        setPrincipal("mofete");
        service.requireAccess();
    }

    @Test
    void resolveEvalUserIdByUsernameIsCached() {
        UserEntity user = new UserEntity();
        user.setId(42L);
        user.setUsername("mofete");
        when(userMapper.selectOne(any())).thenReturn(user);

        assertThat(service.resolveEvalUserId(7L)).isEqualTo(42L);
        assertThat(service.resolveEvalUserId(7L)).isEqualTo(42L);
        verify(userMapper, times(1)).selectOne(any());
    }

    @Test
    void resolveEvalUserIdFallsBackToLegacyIdThenCallerWhenMissingOrError() {
        when(userMapper.selectOne(any())).thenReturn(null);
        assertThat(service.resolveEvalUserId(7L)).isEqualTo(7L);
        properties.getEval().setEvalUserId(99L);
        assertThat(service.resolveEvalUserId(7L)).isEqualTo(99L);

        EvalAccessService failing = new EvalAccessService(properties, userMapper);
        when(userMapper.selectOne(any())).thenThrow(new RuntimeException("db down"));
        assertThat(failing.resolveEvalUserId(11L)).isEqualTo(99L);
        properties.getEval().setEvalUserId(null);
        assertThat(failing.resolveEvalUserId(11L)).isEqualTo(11L);
    }

    private static void setPrincipal(String username) {
        AuthUserPrincipal principal = new AuthUserPrincipal(1L, username, username, List.of("ROLE_USER"));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, List.of()));
    }
}
