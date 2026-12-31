package uct8086.ai.skills.retrieval;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import uct8086.ai.core.config.HarnessProperties;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import uct8086.ai.skills.model.Skill;
import uct8086.ai.skills.model.SkillRoutingResult;
import uct8086.ai.skills.service.SkillPromptBuilder;
import uct8086.ai.skills.service.SkillRegistry;

/**
 * Skill router (progressive disclosure + Skill Tree + retrieve/rerank).
 *
 * <p>Flow:
 * <ol>
 *   <li>load the catalog = system skills + current user's skills (user overrides system
 *       on name clash);</li>
 *   <li>small catalog ({@code total <= auto-inject-threshold}) or
 *       {@code progressive-disclosure=false} → render the Skill Tree directory directly
 *       (no LLM call, no full contents);</li>
 *   <li>large catalog → {@link SkillRetriever} coarse recall (keyword + optional embedding)
 *       → optional {@link SkillReranker} LLM rerank (validated, degrades to recall on any
 *       failure) → budget-bounded candidate directory injection.</li>
 * </ol>
 * All failures degrade gracefully; routing never blocks the agent request.
 */
@Component
public class SkillRouter {

    private static final Logger log = LoggerFactory.getLogger(SkillRouter.class);

    public static final String MODE_DISABLED = "disabled";
    public static final String MODE_EMPTY = "empty";
    public static final String MODE_TREE = "tree";
    public static final String MODE_CATALOG = "catalog";
    public static final String MODE_RETRIEVE = "retrieve";
    public static final String MODE_RETRIEVE_RERANK = "retrieve+rerank";

    private final SkillRegistry skillRegistry;
    private final SkillRetriever retriever;
    private final SkillReranker reranker;
    private final SkillPromptBuilder promptBuilder;
    private final HarnessProperties properties;

    public SkillRouter(SkillRegistry skillRegistry,
                       SkillRetriever retriever,
                       SkillReranker reranker,
                       SkillPromptBuilder promptBuilder,
                       HarnessProperties properties) {
        this.skillRegistry = skillRegistry;
        this.retriever = retriever;
        this.reranker = reranker;
        this.promptBuilder = promptBuilder;
        this.properties = properties;
    }

    /**
     * Route skills for the current query (pass the resolved multi-turn query when available).
     */
    public SkillRoutingResult route(Long userId, String query) {
        HarnessProperties.Skills cfg = properties.getSkills();
        if (!cfg.isEnabled()) {
            return result(List.of(), 0, MODE_DISABLED, "", Map.of());
        }

        List<Skill> all;
        try {
            all = skillRegistry.listAvailableSkills(userId);
        } catch (Exception e) {
            log.warn("[SKILL-ROUTER] failed to load skills for user {}: {}", userId, e.getMessage());
            return result(List.of(), 0, MODE_EMPTY, "", Map.of());
        }
        if (all == null || all.isEmpty()) {
            return result(List.of(), 0, MODE_EMPTY, "", Map.of());
        }
        all = sortByTree(all);
        int maxSkillsInPrompt = cfg.getMaxSkillsInPrompt() > 0 ? cfg.getMaxSkillsInPrompt() : 12;

        if (!cfg.isProgressiveDisclosure()) {
            List<Skill> selected = limit(all, maxSkillsInPrompt);
            String prompt = promptBuilder.buildCatalogPrompt(selected);
            log.info("[SKILL-ROUTER] userId={} mode={} total={} selected={}",
                    userId, MODE_CATALOG, all.size(), selected.size());
            return result(selected, all.size(), MODE_CATALOG, prompt, Map.of());
        }

        int threshold = cfg.getAutoInjectThreshold() > 0 ? cfg.getAutoInjectThreshold() : 12;
        if (all.size() <= threshold) {
            List<Skill> selected = limit(all, maxSkillsInPrompt);
            String prompt = promptBuilder.buildTreePrompt(selected, null);
            log.info("[SKILL-ROUTER] userId={} mode={} total={} selected={} (skip rerank: within threshold {})",
                    userId, MODE_TREE, all.size(), selected.size(), threshold);
            return result(selected, all.size(), MODE_TREE, prompt, Map.of());
        }

        int recallTopK = cfg.getRecallTopK() > 0 ? cfg.getRecallTopK() : 10;
        List<Skill> recall;
        try {
            recall = retriever.retrieve(all, query, recallTopK);
        } catch (Exception e) {
            log.warn("[SKILL-ROUTER] coarse recall failed, degrading: {}", e.getMessage());
            recall = List.of();
        }
        if (recall == null) {
            recall = List.of();
        }

        List<Skill> selected = recall;
        String mode = MODE_RETRIEVE;
        Map<String, String> reasons = Map.of();
        if (!recall.isEmpty() && reranker != null
                && cfg.isRerankEnabled() && cfg.isRerankLlmEnabled()) {
            try {
                Optional<SkillReranker.RerankResult> reranked = reranker.rerank(userId, query, recall);
                if (reranked.isPresent() && !reranked.get().selected().isEmpty()) {
                    List<Skill> rerankedSkills = new ArrayList<>();
                    Map<String, String> rerankReasons = new LinkedHashMap<>();
                    for (SkillReranker.SelectedSkill selection : reranked.get().selected()) {
                        rerankedSkills.add(selection.skill());
                        if (selection.reason() != null && !selection.reason().isBlank()) {
                            rerankReasons.put(selection.skill().name(), selection.reason());
                        }
                    }
                    selected = rerankedSkills;
                    reasons = rerankReasons;
                    mode = MODE_RETRIEVE_RERANK;
                } else {
                    log.info("[SKILL-ROUTER] userId={} rerank degraded to recall ({} candidates)",
                            userId, recall.size());
                }
            } catch (Exception e) {
                log.warn("[SKILL-ROUTER] rerank failed, degrading to recall: {}", e.getMessage());
            }
        }
        selected = limit(selected, maxSkillsInPrompt);
        String prompt = promptBuilder.buildRoutedPrompt(all, selected);
        log.info("[SKILL-ROUTER] userId={} mode={} total={} recalled={} selected={}",
                userId, mode, all.size(), recall.size(), selected.size());
        return result(selected, all.size(), mode, prompt, reasons);
    }

    private static List<Skill> sortByTree(List<Skill> skills) {
        return skills.stream()
                .filter(s -> s != null)
                .sorted(Comparator.comparing(Skill::category)
                        .thenComparing(Skill::subcategory)
                        .thenComparing(Skill::name))
                .toList();
    }

    private static List<Skill> limit(List<Skill> skills, int max) {
        if (skills == null || skills.isEmpty() || max <= 0) {
            return List.of();
        }
        return skills.size() <= max ? List.copyOf(skills) : List.copyOf(skills.subList(0, max));
    }

    private static SkillRoutingResult result(List<Skill> selected, int total, String mode,
                                             String promptText, Map<String, String> reasons) {
        return new SkillRoutingResult(selected, total, mode, promptText, reasons);
    }
}
