package uct8086.ai.sandbox;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import uct8086.ai.core.config.HarnessProperties;

/**
 * Environment allow-list handling for both sandbox modes.
 *
 * <p>Process/docker-CLI mode: the inherited environment is cleared and only the
 * allow-listed keys plus mandatory OS basics (PATH; Windows SystemRoot/ComSpec/PATHEXT/
 * WINDIR so the host shell/docker CLI can start) are passed. Docker container mode:
 * host environment is never inherited; allow-listed keys (excluding host-specific
 * PATH/OS/home/temp keys) present on the host are forwarded explicitly via
 * {@code -e KEY=VALUE}. Values are never logged.
 */
public final class SandboxEnvironment {

    private static final Set<String> WINDOWS_MANDATORY = Set.of(
            "PATH", "SYSTEMROOT", "COMSPEC", "PATHEXT", "WINDIR");

    private static final Set<String> DOCKER_SKIPPED = Set.of(
            "PATH", "SYSTEMROOT", "COMSPEC", "PATHEXT", "WINDIR", "HOME", "TEMP", "TMP");

    private SandboxEnvironment() {
    }

    public static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    /** Environment for the host shell / docker CLI process, cleared to the allow-list. */
    public static Map<String, String> hostEnvironment(HarnessProperties.Sandbox config) {
        Set<String> allowed = allowedUpperKeys(config);
        allowed.add("PATH");
        if (isWindows()) {
            allowed.addAll(WINDOWS_MANDATORY);
        }
        Map<String, String> result = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : System.getenv().entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) {
                continue;
            }
            if (allowed.contains(entry.getKey().toUpperCase(Locale.ROOT))) {
                result.put(entry.getKey(), entry.getValue());
            }
        }
        return result;
    }

    /**
     * Explicit {@code -e KEY=VALUE} entries forwarded into the docker container. Only
     * allow-listed keys present in the host environment are forwarded; host-specific
     * keys (PATH/OS/home/temp) are skipped so the image's own PATH/layout is kept.
     */
    public static Map<String, String> dockerForwardEnvironment(HarnessProperties.Sandbox config) {
        Set<String> allowed = allowedUpperKeys(config);
        Map<String, String> result = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : System.getenv().entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) {
                continue;
            }
            String upper = entry.getKey().toUpperCase(Locale.ROOT);
            if (!allowed.contains(upper) || DOCKER_SKIPPED.contains(upper)) {
                continue;
            }
            result.put(entry.getKey(), entry.getValue());
        }
        return result;
    }

    /** List form of {@link #dockerForwardEnvironment} preserving map order. */
    public static List<String> dockerForwardEnvAssignments(HarnessProperties.Sandbox config) {
        List<String> assignments = new ArrayList<>();
        for (Map.Entry<String, String> entry : dockerForwardEnvironment(config).entrySet()) {
            assignments.add(entry.getKey() + "=" + entry.getValue());
        }
        return assignments;
    }

    private static Set<String> allowedUpperKeys(HarnessProperties.Sandbox config) {
        Set<String> allowed = new LinkedHashSet<>();
        if (config != null && config.getEnvAllowlist() != null) {
            for (String key : config.getEnvAllowlist()) {
                if (key != null && !key.isBlank()) {
                    allowed.add(key.trim().toUpperCase(Locale.ROOT));
                }
            }
        }
        return allowed;
    }
}
