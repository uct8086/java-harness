package uct8086.ai.core.conversation.understanding;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import uct8086.ai.core.config.HarnessProperties;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Optional domain hints appended to the LLM understanding prompt.
 *
 * <p>Hints come from {@code uct8086.ai.conversation.domain-hints} and/or a classpath or
 * filesystem file ({@code uct8086.ai.conversation.domain-hints-file}). They are only
 * reference context for the model — never a whitelist or validation rule. Missing,
 * unreadable or empty sources degrade silently to an empty list.
 */
@Component
public class DomainHintsProvider {

    private static final Logger log = LoggerFactory.getLogger(DomainHintsProvider.class);
    private static final int MAX_HINTS = 100;
    private static final int MAX_HINT_CHARS = 300;
    private static final int MAX_FILE_LINES = 50;

    private final HarnessProperties properties;

    public DomainHintsProvider(HarnessProperties properties) {
        this.properties = properties;
    }

    /** Effective hints in configured order, de-duplicated and bounded; never {@code null}. */
    public List<String> hints() {
        HarnessProperties.Conversation cfg = properties != null ? properties.getConversation() : null;
        if (cfg == null) {
            return List.of();
        }
        Set<String> hints = new LinkedHashSet<>();
        if (cfg.getDomainHints() != null) {
            for (String hint : cfg.getDomainHints()) {
                addHint(hints, hint);
            }
        }
        String file = cfg.getDomainHintsFile();
        if (file != null && !file.isBlank()) {
            for (String hint : readFileHints(file.trim())) {
                addHint(hints, hint);
            }
        }
        return hints.stream().limit(MAX_HINTS).toList();
    }

    private static void addHint(Set<String> hints, String hint) {
        if (hint == null) {
            return;
        }
        String trimmed = hint.trim();
        if (trimmed.isEmpty()) {
            return;
        }
        if (trimmed.length() > MAX_HINT_CHARS) {
            trimmed = trimmed.substring(0, MAX_HINT_CHARS);
        }
        hints.add(trimmed);
    }

    private List<String> readFileHints(String location) {
        try {
            List<String> lines;
            if (location.startsWith("classpath:")) {
                String resource = location.substring("classpath:".length());
                while (resource.startsWith("/")) {
                    resource = resource.substring(1);
                }
                ClassLoader loader = Thread.currentThread().getContextClassLoader();
                if (loader == null) {
                    loader = DomainHintsProvider.class.getClassLoader();
                }
                try (InputStream in = loader.getResourceAsStream(resource)) {
                    if (in == null) {
                        log.debug("[CONVERSATION-HINTS] classpath hints file not found: {}", resource);
                        return List.of();
                    }
                    lines = new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().toList();
                }
            } else {
                String path = location.startsWith("file:")
                        ? location.substring("file:".length()) : location;
                Path file = Path.of(path);
                if (!Files.isRegularFile(file)) {
                    log.debug("[CONVERSATION-HINTS] hints file not found: {}", path);
                    return List.of();
                }
                lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            }
            List<String> hints = new ArrayList<>();
            for (String line : lines) {
                String trimmed = line == null ? "" : line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    continue;
                }
                hints.add(trimmed);
                if (hints.size() >= MAX_FILE_LINES) {
                    break;
                }
            }
            return hints;
        } catch (Exception e) {
            log.debug("[CONVERSATION-HINTS] failed to read hints file '{}': {}", location, e.toString());
            return List.of();
        }
    }
}
