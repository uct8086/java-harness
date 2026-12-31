package uct8086.ai.skills.retrieval;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import uct8086.ai.core.config.HarnessProperties;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import uct8086.ai.skills.model.Skill;

/**
 * Skill recall (coarse ranking) for the skill directory.
 *
 * <p>Hybrid score over positive fields only — {@code name}, {@code description},
 * {@code whenToUse}, {@code category}/{@code subcategory} and {@code tags}
 * (never {@code whenNotToUse}, which is an exclusion boundary, not a recall signal):
 * <ul>
 *   <li>weighted keyword / token matching (English words + CJK bigrams);</li>
 *   <li>optional embedding cosine similarity (Ollama bge-m3 via {@link EmbeddingModel});</li>
 * </ul>
 * When the embedding model is disabled, unavailable or fails, retrieval degrades
 * silently to keyword-only scoring and never blocks the request.
 */
@Component
public class SkillRetriever {

    private static final Logger log = LoggerFactory.getLogger(SkillRetriever.class);

    private static final Pattern TOKEN_RUN = Pattern.compile("[a-z0-9]+|[\\u4e00-\\u9fff]+");
    private static final double WEIGHT_NAME = 3.0;
    private static final double WEIGHT_WHEN_TO_USE = 2.5;
    private static final double WEIGHT_TAGS = 2.5;
    private static final double WEIGHT_DESCRIPTION = 1.5;
    private static final double WEIGHT_CATEGORY = 1.0;
    private static final double PHRASE_BONUS_NAME = 5.0;
    private static final double PHRASE_BONUS_WHEN_TO_USE = 3.0;
    private static final int MAX_EMBEDDING_CACHE_ENTRIES = 512;

    private final HarnessProperties properties;
    private final Map<String, float[]> embeddingCache = new ConcurrentHashMap<>();

    @Autowired(required = false)
    @Qualifier("ollamaEmbeddingModel")
    private EmbeddingModel embeddingModel;

    public SkillRetriever(HarnessProperties properties) {
        this.properties = properties;
    }

    /** Writable for tests / non-Spring wiring. */
    public void setEmbeddingModel(EmbeddingModel embeddingModel) {
        this.embeddingModel = embeddingModel;
    }

    /** Retrieve the top-K matching skills without a category filter. */
    public List<Skill> retrieve(List<Skill> skills, String query, int topK) {
        return retrieve(skills, query, topK, null);
    }

    /**
     * Retrieve the top-K matching skills, optionally filtered by category/subcategory.
     *
     * @param categoryFilter matches a category, a subcategory, or {@code "类别/子类"}
     *                       (case-insensitive); null/blank means no filter
     */
    public List<Skill> retrieve(List<Skill> skills, String query, int topK, String categoryFilter) {
        if (skills == null || skills.isEmpty() || topK <= 0) {
            return List.of();
        }
        List<Skill> filtered = new ArrayList<>();
        for (Skill skill : skills) {
            if (skill != null && matchesCategory(skill, categoryFilter)) {
                filtered.add(skill);
            }
        }
        if (filtered.isEmpty()) {
            return List.of();
        }

        String normalizedQuery = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        if (normalizedQuery.isEmpty()) {
            return filtered.stream()
                    .sorted(Comparator.comparing(Skill::name))
                    .limit(topK)
                    .toList();
        }

        Set<String> queryTokens = tokenize(query);
        float[] queryEmbedding = embedSafe(query);
        double embeddingWeight = properties.getSkills().getEmbeddingWeight() > 0
                ? properties.getSkills().getEmbeddingWeight() : 2.0;

        List<ScoredSkill> scored = new ArrayList<>(filtered.size());
        for (Skill skill : filtered) {
            double score = keywordScore(skill, queryTokens, normalizedQuery);
            if (queryEmbedding != null) {
                float[] skillEmbedding = embedSafe(embeddingText(skill));
                if (skillEmbedding != null && skillEmbedding.length == queryEmbedding.length) {
                    double similarity = cosine(queryEmbedding, skillEmbedding);
                    if (!Double.isNaN(similarity)) {
                        score += Math.max(0.0, similarity) * embeddingWeight;
                    }
                }
            }
            scored.add(new ScoredSkill(skill, score));
        }

        return scored.stream()
                .filter(s -> s.score() > 0.0)
                .sorted(Comparator.comparingDouble(ScoredSkill::score).reversed()
                        .thenComparing(s -> s.skill().name()))
                .limit(topK)
                .map(ScoredSkill::skill)
                .toList();
    }

    /** Whether the skill belongs to the given category/subcategory filter. */
    public static boolean matchesCategory(Skill skill, String categoryFilter) {
        if (categoryFilter == null || categoryFilter.isBlank()) {
            return true;
        }
        if (skill == null) {
            return false;
        }
        String filter = categoryFilter.trim().toLowerCase(Locale.ROOT);
        String category = skill.category() == null ? "" : skill.category().toLowerCase(Locale.ROOT);
        String subcategory = skill.subcategory() == null ? "" : skill.subcategory().toLowerCase(Locale.ROOT);
        if (filter.equals(category) || filter.equals(subcategory)) {
            return true;
        }
        if (filter.equals(category + "/" + subcategory)) {
            return true;
        }
        if (filter.contains("/") || filter.contains("／")) {
            String[] parts = filter.split("[/／]", 2);
            String catPart = parts[0].trim();
            String subPart = parts.length > 1 ? parts[1].trim() : "";
            return catPart.equals(category) && (subPart.isEmpty() || subPart.equals(subcategory));
        }
        return false;
    }

    static Set<String> tokenize(String text) {
        Set<String> tokens = new LinkedHashSet<>();
        if (text == null || text.isBlank()) {
            return tokens;
        }
        Matcher matcher = TOKEN_RUN.matcher(text.toLowerCase(Locale.ROOT));
        while (matcher.find()) {
            String run = matcher.group();
            char first = run.charAt(0);
            boolean cjk = first >= '\u4e00' && first <= '\u9fff';
            if (cjk) {
                if (run.length() == 1) {
                    tokens.add(run);
                } else {
                    if (run.length() <= 12) {
                        tokens.add(run);
                    }
                    for (int i = 0; i + 2 <= run.length(); i++) {
                        tokens.add(run.substring(i, i + 2));
                    }
                }
            } else if (run.length() >= 2) {
                tokens.add(run);
            }
        }
        return tokens;
    }

    private static double keywordScore(Skill skill, Set<String> queryTokens, String normalizedQuery) {
        Map<String, Double> tokenWeights = new HashMap<>();
        addWeights(tokenWeights, tokenize(skill.name()), WEIGHT_NAME);
        addWeights(tokenWeights, tokenize(skill.whenToUse()), WEIGHT_WHEN_TO_USE);
        addWeights(tokenWeights, tokenize(skill.description()), WEIGHT_DESCRIPTION);
        addWeights(tokenWeights, tokenize(skill.category() + " " + skill.subcategory()), WEIGHT_CATEGORY);
        addWeights(tokenWeights, tokenize(tags(skill)), WEIGHT_TAGS);
        // whenNotToUse is deliberately NOT tokenized for recall.

        double score = 0.0;
        for (String token : queryTokens) {
            Double weight = tokenWeights.get(token);
            if (weight != null) {
                score += weight;
            }
        }
        String name = skill.name() == null ? "" : skill.name().toLowerCase(Locale.ROOT);
        if (!name.isEmpty() && normalizedQuery.contains(name)) {
            score += PHRASE_BONUS_NAME;
        }
        String whenToUse = skill.whenToUse() == null ? "" : skill.whenToUse().toLowerCase(Locale.ROOT);
        if (normalizedQuery.length() >= 2 && !whenToUse.isEmpty()
                && whenToUse.contains(normalizedQuery)) {
            score += PHRASE_BONUS_WHEN_TO_USE;
        }
        return score;
    }

    private static void addWeights(Map<String, Double> tokenWeights, Set<String> tokens, double weight) {
        for (String token : tokens) {
            tokenWeights.merge(token, weight, Math::max);
        }
    }

    private static String tags(Skill skill) {
        Map<String, String> metadata = skill.metadata();
        if (metadata == null || metadata.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> entry : metadata.entrySet()) {
            String key = entry.getKey() == null ? "" : entry.getKey().toLowerCase(Locale.ROOT)
                    .replace("_", "").replace("-", "");
            if ("tags".equals(key) || "keywords".equals(key)) {
                if (entry.getValue() != null) {
                    sb.append(entry.getValue()).append(' ');
                }
            }
        }
        return sb.toString();
    }

    private static String embeddingText(Skill skill) {
        return skill.name() + "\n" + skill.description() + "\n" + skill.whenToUse()
                + "\n" + skill.category() + "/" + skill.subcategory()
                + "\n" + tags(skill);
    }

    private float[] embedSafe(String text) {
        if (!properties.getSkills().isEmbeddingEnabled() || embeddingModel == null
                || text == null || text.isBlank()) {
            return null;
        }
        float[] cached = embeddingCache.get(text);
        if (cached != null) {
            return cached;
        }
        try {
            float[] vector = embeddingModel.embed(text);
            if (vector == null || vector.length == 0) {
                return null;
            }
            if (embeddingCache.size() >= MAX_EMBEDDING_CACHE_ENTRIES) {
                embeddingCache.clear();
            }
            embeddingCache.put(text, vector);
            return vector;
        } catch (Exception e) {
            log.warn("[SKILL-RETRIEVE] embedding failed, falling back to keyword-only scoring: {}",
                    e.getMessage());
            return null;
        }
    }

    static double cosine(float[] a, float[] b) {
        if (a == null || b == null || a.length != b.length || a.length == 0) {
            return 0.0;
        }
        double dot = 0.0;
        double normA = 0.0;
        double normB = 0.0;
        for (int i = 0; i < a.length; i++) {
            dot += (double) a[i] * b[i];
            normA += (double) a[i] * a[i];
            normB += (double) b[i] * b[i];
        }
        if (normA == 0.0 || normB == 0.0) {
            return 0.0;
        }
        return dot / (Math.sqrt(normA) * Math.sqrt(normB));
    }

    private record ScoredSkill(Skill skill, double score) {
    }
}
