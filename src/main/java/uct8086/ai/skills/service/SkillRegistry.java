package uct8086.ai.skills.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import uct8086.ai.core.config.HarnessProperties;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import uct8086.ai.skills.model.Skill;
import uct8086.ai.skills.model.SkillMetadataPatch;
import uct8086.ai.skills.persistence.SkillEntity;
import uct8086.ai.skills.persistence.SkillMapper;

/**
 * Registry for skills.
 *
 * <p>Two distinct skill scopes:
 * <ul>
 *   <li><b>System skills</b> — bundled with the application, loaded from the project
 *       directory at startup and shared across all users. These are code assets and
 *       remain filesystem-backed (not in MySQL).</li>
 *   <li><b>User skills</b> — created per-user at runtime, persisted in MySQL
 *       ({@code harness_skill} table) so they survive restarts and are shared across
 *       horizontally-scaled instances.</li>
 * </ul>
 */
@Component
public class SkillRegistry {

    private static final Logger log = LoggerFactory.getLogger(SkillRegistry.class);

    private final SkillLoader skillLoader;
    private final SkillMapper skillMapper;
    private final ObjectMapper objectMapper;

    // System-wide skills loaded from the project directory at startup (shared).
    private final Map<String, Skill> systemSkills = new ConcurrentHashMap<>();

    public SkillRegistry(SkillLoader skillLoader,
                         SkillMapper skillMapper,
                         ObjectMapper objectMapper,
                         HarnessProperties properties) {
        this.skillLoader = skillLoader;
        this.skillMapper = skillMapper;
        this.objectMapper = objectMapper;
    }

    /**
     * Load system-wide skills from a directory (startup, shared across users).
     */
    public void loadFromDirectory(Path directory) {
        Map<String, Skill> loaded = skillLoader.loadFromDirectory(directory);
        systemSkills.putAll(loaded);
        log.info("Loaded {} system skills from {}", loaded.size(), directory);
    }

    /**
     * Register a user-owned skill, persisted to MySQL.
     * Normalizes/validates the skill via {@link SkillNormalizer} before persisting.
     */
    public void register(Long userId, Skill skill) {
        registerAndReturn(userId, skill);
    }

    /**
     * Register a user-owned skill and return the normalized skill that was persisted.
     */
    public Skill registerAndReturn(Long userId, Skill skill) {
        Skill normalized = SkillNormalizer.normalize(skill);
        SkillEntity existing = findByUserAndName(userId, normalized.name());
        SkillEntity entity = toEntity(userId, normalized);
        if (existing != null) {
            entity.setId(existing.getId());
            entity.setCreatedAt(existing.getCreatedAt());
            skillMapper.updateById(entity);
        } else {
            skillMapper.insert(entity);
        }
        log.info("Registered skill for user {}: {} [{}/{}]",
                userId, normalized.name(), normalized.category(), normalized.subcategory());
        return normalized;
    }

    /**
     * Partially update a user-owned skill's metadata (description / routing fields).
     *
     * <p>Patch semantics: {@code null} in the patch leaves the existing value unchanged;
     * an explicit empty string is normalized by {@link SkillNormalizer} (category /
     * subcategory → {@value Skill#UNCATEGORIZED}, whenNotToUse → {@code null},
     * whenToUse → current description, description → empty allowed). The skill's
     * {@code name}, {@code content}, {@code metadata}, {@code id} and {@code createdAt}
     * are always preserved. {@code "大类/子类"} shorthand in category still goes through
     * {@link Skill#splitCategory}.
     *
     * @return the updated normalized skill, or {@link Optional#empty()} when the user
     *         has no skill with that name (never creates a skill or touches another user)
     */
    public Optional<Skill> updateMetadata(Long userId, String name, SkillMetadataPatch patch) {
        if (userId == null || name == null || name.isBlank()) {
            return Optional.empty();
        }
        String trimmedName = name.trim();
        SkillEntity existing = findByUserAndName(userId, trimmedName);
        if (existing == null) {
            return Optional.empty();
        }

        Skill current = toSkill(existing);
        SkillMetadataPatch effective = patch != null ? patch : SkillMetadataPatch.empty();

        String description = effective.description() != null
                ? effective.description() : current.description();
        String whenToUse = effective.whenToUse() != null
                ? effective.whenToUse() : current.whenToUse();
        String whenNotToUse = effective.whenNotToUse() != null
                ? effective.whenNotToUse() : current.whenNotToUse();
        String category = effective.category() != null
                ? effective.category() : current.category();
        String subcategory = effective.subcategory() != null
                ? effective.subcategory() : resolveSubcategory(current, effective);

        Skill raw = new Skill(
                current.name(),
                description,
                existing.getContent(),
                null,
                current.metadata(),
                whenToUse,
                whenNotToUse,
                category,
                subcategory);
        Skill normalized = SkillNormalizer.normalize(raw);

        LocalDateTime now = LocalDateTime.now();
        SkillEntity entity = toEntity(userId, normalized);
        entity.setId(existing.getId());
        entity.setCreatedAt(existing.getCreatedAt());
        entity.setUpdatedAt(now);
        // Preserve content and metadata_json verbatim (no re-serialization drift).
        entity.setContent(existing.getContent());
        entity.setMetadataJson(existing.getMetadataJson());
        skillMapper.updateById(entity);
        log.info("[SKILL-UPDATE] userId={} name={} category={} subcategory={}",
                userId, normalized.name(), normalized.category(), normalized.subcategory());
        return Optional.of(normalized);
    }

    public Optional<Skill> getSkill(Long userId, String name) {
        SkillEntity entity = findByUserAndName(userId, name);
        return entity != null ? Optional.of(toSkill(entity)) : Optional.empty();
    }

    public Optional<String> getSkillContent(Long userId, String name) {
        return getSkill(userId, name).map(Skill::content);
    }

    /**
     * List user-owned skills for the given user (from MySQL).
     */
    public List<Skill> listSkills(Long userId) {
        List<SkillEntity> entities = skillMapper.findByUserIdOrderByNameAsc(userId);
        return entities == null ? List.of() : entities.stream().map(this::toSkill).toList();
    }

    /**
     * List system-wide skills (shared).
     */
    public List<Skill> listSystemSkills() {
        return systemSkills.values().stream().sorted(Comparator.comparing(Skill::name)).toList();
    }

    /**
     * Number of system skills.
     */
    public int size() {
        return systemSkills.size();
    }

    public boolean hasSkill(Long userId, String name) {
        return findByUserAndName(userId, name) != null;
    }

    public List<String> getAllContents() {
        return systemSkills.values().stream().map(Skill::content).toList();
    }

    /**
     * All skills available to a user: system skills plus the user's own skills.
     * When a user skill has the same name as a system skill, the user skill wins.
     * Used by routing / skill_search; {@link #getAllContents()} remains only for
     * legacy callers.
     */
    public List<Skill> listAvailableSkills(Long userId) {
        Map<String, Skill> byName = new LinkedHashMap<>();
        listSystemSkills().forEach(s -> byName.put(s.name(), s));
        if (userId != null) {
            try {
                listSkills(userId).forEach(s -> byName.put(s.name(), s));
            } catch (Exception e) {
                log.warn("Failed to load user skills for user {}: {}", userId, e.getMessage());
            }
        }
        return new ArrayList<>(byName.values());
    }

    /**
     * Resolve one skill for a user (own user skill first, then system skill), enforcing
     * ownership: other users' skills are never visible. Used by {@code skill_load}.
     */
    public Optional<Skill> getAvailableSkill(Long userId, String name) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        String trimmed = name.trim();
        if (userId != null) {
            try {
                Optional<Skill> own = getSkill(userId, trimmed);
                if (own.isPresent()) {
                    return own;
                }
            } catch (Exception e) {
                log.warn("Failed to load user skill '{}' for user {}: {}", trimmed, userId, e.getMessage());
            }
        }
        return Optional.ofNullable(systemSkills.get(trimmed));
    }

    // ========== Persistence helpers ==========

    private SkillEntity findByUserAndName(Long userId, String name) {
        return skillMapper.findByUserIdAndName(userId, name);
    }

    /**
     * When the patch supplies a category with a slash shorthand ("大类/子类") and does
     * not supply a subcategory, let {@link Skill#splitCategory} derive the subcategory
     * from the shorthand instead of keeping the previous subcategory. Otherwise keep
     * the existing subcategory (patch semantics).
     */
    private static String resolveSubcategory(Skill current, SkillMetadataPatch patch) {
        String patchCategory = patch.category();
        if (patchCategory != null
                && (patchCategory.indexOf('/') >= 0 || patchCategory.indexOf('／') >= 0)) {
            return "";
        }
        return current.subcategory();
    }

    private SkillEntity toEntity(Long userId, Skill skill) {
        SkillEntity e = new SkillEntity();
        e.setUserId(userId);
        e.setName(skill.name());
        e.setDescription(skill.description());
        e.setContent(skill.content());
        e.setMetadataJson(serializeMetadata(skill.metadata()));
        e.setWhenToUse(skill.whenToUse());
        e.setWhenNotToUse(skill.whenNotToUse());
        e.setCategory(skill.category());
        e.setSubcategory(skill.subcategory());
        LocalDateTime now = LocalDateTime.now();
        e.setCreatedAt(now);
        e.setUpdatedAt(now);
        return e;
    }

    private Skill toSkill(SkillEntity entity) {
        Map<String, String> metadata = deserializeMetadata(entity.getMetadataJson());
        return new Skill(
                entity.getName(),
                entity.getDescription(),
                entity.getContent(),
                null,
                metadata,
                firstNonBlank(entity.getWhenToUse(),
                        metadataLookup(metadata, "whentouse", "triggers", "trigger")),
                firstNonBlank(entity.getWhenNotToUse(),
                        metadataLookup(metadata, "whennottouse", "whennotuse")),
                firstNonBlank(entity.getCategory(), metadataLookup(metadata, "category")),
                firstNonBlank(entity.getSubcategory(),
                        metadataLookup(metadata, "subcategory"))
        );
    }

    private static String firstNonBlank(String first, String fallback) {
        if (first != null && !first.isBlank()) {
            return first;
        }
        return fallback;
    }

    private static String metadataLookup(Map<String, String> metadata, String... normalizedKeys) {
        if (metadata == null || metadata.isEmpty()) {
            return null;
        }
        Set<String> wanted = Set.of(normalizedKeys);
        for (Map.Entry<String, String> entry : metadata.entrySet()) {
            String key = entry.getKey();
            if (key == null) {
                continue;
            }
            String normalized = key.toLowerCase(Locale.ROOT)
                    .replace("_", "").replace("-", "").replace(" ", "");
            if (wanted.contains(normalized) && entry.getValue() != null
                    && !entry.getValue().isBlank()) {
                return entry.getValue().trim();
            }
        }
        return null;
    }

    private String serializeMetadata(Map<String, String> metadata) {
        if (metadata == null || metadata.isEmpty()) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(metadata);
        } catch (Exception e) {
            log.warn("Failed to serialize skill metadata", e);
            return null;
        }
    }

    private Map<String, String> deserializeMetadata(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            log.warn("Failed to deserialize skill metadata", e);
            return Map.of();
        }
    }
}
