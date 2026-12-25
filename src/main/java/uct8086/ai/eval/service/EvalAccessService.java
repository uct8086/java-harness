package uct8086.ai.eval.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import uct8086.ai.auth.entity.AuthUserPrincipal;
import uct8086.ai.auth.entity.UserEntity;
import uct8086.ai.auth.mapper.UserMapper;
import uct8086.ai.auth.service.CurrentUser;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.eval.model.EvalError;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Evaluation access control and dedicated eval-user resolution.
 *
 * <p>Only usernames in {@code uct8086.ai.eval.allowed-usernames} (default {@code mofete})
 * may use the evaluation API; roles such as {@code ROLE_ADMIN} are intentionally NOT
 * granted implicit access. Trial execution and fixture seeding run as the dedicated
 * eval user resolved from {@code uct8086.ai.eval.eval-username} (legacy
 * {@code eval-user-id} remains supported as a fallback).
 */
@Service
public class EvalAccessService {

    private static final Logger log = LoggerFactory.getLogger(EvalAccessService.class);

    private final HarnessProperties properties;
    private final UserMapper userMapper;
    private final ConcurrentHashMap<String, Long> resolvedUserIds = new ConcurrentHashMap<>();

    @Autowired
    public EvalAccessService(HarnessProperties properties, UserMapper userMapper) {
        this.properties = properties;
        this.userMapper = userMapper;
    }

    /**
     * Whether the given username is allowed to call evaluation endpoints. Case-insensitive,
     * surrounding whitespace ignored, null/blank denied.
     */
    public boolean canEvaluate(String username) {
        if (username == null || username.isBlank()) {
            return false;
        }
        String candidate = username.trim();
        List<String> allowed = properties.getEval().getAllowedUsernames();
        if (allowed == null) {
            return false;
        }
        for (String name : allowed) {
            if (name != null && !name.isBlank() && name.trim().equalsIgnoreCase(candidate)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Enforce evaluation access for the current security principal.
     *
     * @throws EvalError.Forbidden when authenticated but not in the allow-list
     * @throws IllegalStateException when there is no authenticated principal
     */
    public void requireAccess() {
        AuthUserPrincipal principal = CurrentUser.principal();
        if (principal == null) {
            throw new IllegalStateException("unauthenticated");
        }
        if (!canEvaluate(principal.username())) {
            throw new EvalError.Forbidden("仅评测专用用户可使用评测功能");
        }
    }

    /**
     * Resolve the dedicated eval user id from {@code eval-username} (cached after first
     * successful lookup). When the user does not exist/fails, logs a warning and falls
     * back to legacy {@code eval-user-id} (if configured) and then to {@code fallback}.
     */
    public Long resolveEvalUserId(Long fallback) {
        HarnessProperties.Eval eval = properties.getEval();
        String username = eval.getEvalUsername();
        if (username != null && !username.isBlank() && userMapper != null) {
            String trimmed = username.trim();
            String cacheKey = trimmed.toLowerCase(Locale.ROOT);
            Long cached = resolvedUserIds.get(cacheKey);
            if (cached != null) {
                return cached;
            }
            try {
                UserEntity user = userMapper.selectOne(
                        Wrappers.<UserEntity>lambdaQuery().eq(UserEntity::getUsername, trimmed));
                if (user != null && user.getId() != null) {
                    resolvedUserIds.put(cacheKey, user.getId());
                    return user.getId();
                }
                log.warn("[EVAL-ACCESS] eval user '{}' not found in auth_user; falling back", trimmed);
            } catch (Exception e) {
                log.warn("[EVAL-ACCESS] failed to resolve eval user '{}': {}; falling back",
                        trimmed, e.getMessage());
            }
        }
        Long legacy = eval.getEvalUserId();
        if (legacy != null) {
            return legacy;
        }
        return fallback;
    }

    /** Visible for tests: forget cached eval user resolution. */
    public void clearCache() {
        resolvedUserIds.clear();
    }
}
