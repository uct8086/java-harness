package uct8086.ai.skills.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import uct8086.ai.core.config.HarnessProperties;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import uct8086.ai.skills.model.Skill;
import uct8086.ai.skills.model.SkillMetadataPatch;
import uct8086.ai.skills.persistence.SkillEntity;
import uct8086.ai.skills.persistence.SkillMapper;
import uct8086.ai.skills.support.SkillTestFixtures;

class SkillRegistryTest {

    private SkillLoader skillLoader;
    private SkillMapper skillMapper;
    private SkillRegistry registry;

    @BeforeEach
    void setUp() {
        skillLoader = mock(SkillLoader.class);
        skillMapper = mock(SkillMapper.class);
        registry = new SkillRegistry(skillLoader, skillMapper, new ObjectMapper(), new HarnessProperties());
    }

    private static SkillEntity entity(String name, String description, String content,
                                      String metadataJson, String whenToUse, String whenNotToUse,
                                      String category, String subcategory) {
        SkillEntity e = new SkillEntity();
        e.setId(1L);
        e.setUserId(7L);
        e.setName(name);
        e.setDescription(description);
        e.setContent(content);
        e.setMetadataJson(metadataJson);
        e.setWhenToUse(whenToUse);
        e.setWhenNotToUse(whenNotToUse);
        e.setCategory(category);
        e.setSubcategory(subcategory);
        return e;
    }

    private void loadSystemSkills() {
        Skill shared = SkillTestFixtures.systemSkill("shared", "系统描述", "系统触发", null,
                "通用", "系统", "SYSTEM_SHARED_CONTENT");
        Skill sysOnly = SkillTestFixtures.systemSkill("sys-only", "仅系统", "系统触发", null,
                "通用", "系统", "SYSTEM_ONLY_CONTENT");
        when(skillLoader.loadFromDirectory(any(Path.class)))
                .thenReturn(Map.of("shared", shared, "sys-only", sysOnly));
        registry.loadFromDirectory(Path.of("/tmp/skills"));
    }

    @Test
    void registerNormalizesAndPersistsV2Columns() {
        when(skillMapper.findByUserIdAndName(7L, "ppt-generator")).thenReturn(null);
        Skill raw = new Skill(
                "  ppt-generator  ",
                "当用户要求制作汇报材料、融资路演或演示文稿时使用",
                "body",
                null,
                Map.of("source", "test"),
                "  ",
                "   ",
                "办公/演示文稿",
                null);

        Skill returned = registry.registerAndReturn(7L, raw);

        assertThat(returned.name()).isEqualTo("ppt-generator");
        assertThat(returned.whenToUse()).isEqualTo(returned.description());
        assertThat(returned.whenNotToUse()).isNull();
        assertThat(returned.category()).isEqualTo("办公");
        assertThat(returned.subcategory()).isEqualTo("演示文稿");

        ArgumentCaptor<SkillEntity> captor = ArgumentCaptor.forClass(SkillEntity.class);
        verify(skillMapper).insert(captor.capture());
        SkillEntity inserted = captor.getValue();
        assertThat(inserted.getUserId()).isEqualTo(7L);
        assertThat(inserted.getName()).isEqualTo("ppt-generator");
        assertThat(inserted.getWhenToUse()).isEqualTo(returned.description());
        assertThat(inserted.getWhenNotToUse()).isNull();
        assertThat(inserted.getCategory()).isEqualTo("办公");
        assertThat(inserted.getSubcategory()).isEqualTo("演示文稿");
        assertThat(inserted.getMetadataJson()).contains("source");
        assertThat(inserted.getCreatedAt()).isNotNull();
    }

    @Test
    void registerRejectsBlankNameBeforePersistenceAndDoesNotFailOnGenericDescription() {
        assertThatThrownBy(() -> registry.register(7L,
                new Skill("   ", "负责生成 PPT", "body", null)))
                .isInstanceOf(IllegalArgumentException.class);
        verify(skillMapper, never()).insert(any(SkillEntity.class));

        when(skillMapper.findByUserIdAndName(7L, "generic")).thenReturn(null);
        registry.register(7L, new Skill("generic", "负责生成 PPT", "body", null));
        verify(skillMapper).insert(any(SkillEntity.class));
    }

    @Test
    void registerUpdatesExistingRowKeepingIdAndCreatedAt() {
        LocalDateTime created = LocalDateTime.of(2026, 1, 2, 3, 4, 5);
        SkillEntity existing = entity("existing", "old", "old body", null, null, null, null, null);
        existing.setId(5L);
        existing.setCreatedAt(created);
        when(skillMapper.findByUserIdAndName(7L, "existing")).thenReturn(existing);

        registry.register(7L, SkillTestFixtures.userSkill(
                "existing", "当用户要求更新时使用", "当用户要求更新时使用", "不适用时不要使用",
                "办公", "文档", "new body"));

        ArgumentCaptor<SkillEntity> captor = ArgumentCaptor.forClass(SkillEntity.class);
        verify(skillMapper).updateById(captor.capture());
        verify(skillMapper, never()).insert(any(SkillEntity.class));
        SkillEntity updated = captor.getValue();
        assertThat(updated.getId()).isEqualTo(5L);
        assertThat(updated.getCreatedAt()).isEqualTo(created);
        assertThat(updated.getContent()).isEqualTo("new body");
        assertThat(updated.getWhenNotToUse()).isEqualTo("不适用时不要使用");
    }

    @Test
    void updateMetadataUpdatesDescriptionWhenFieldsAndClearsEmptyValues() {
        LocalDateTime created = LocalDateTime.of(2026, 1, 2, 3, 4, 5);
        LocalDateTime oldUpdated = LocalDateTime.of(2026, 1, 3, 3, 4, 5);
        SkillEntity existing = entity("router", "旧描述", "old body", "{\"source\":\"test\"}",
                "旧触发", "旧排除", "旧类", "旧子");
        existing.setCreatedAt(created);
        existing.setUpdatedAt(oldUpdated);
        when(skillMapper.findByUserIdAndName(7L, "router")).thenReturn(existing);

        Skill updated = registry.updateMetadata(7L, "router", new SkillMetadataPatch(
                "当用户要求制作汇报材料与演示文稿时使用", "", "", null, null)).orElseThrow();

        assertThat(updated.description()).isEqualTo("当用户要求制作汇报材料与演示文稿时使用");
        assertThat(updated.whenToUse()).isEqualTo(updated.description());
        assertThat(updated.whenNotToUse()).isNull();
        assertThat(updated.category()).isEqualTo("旧类");
        assertThat(updated.subcategory()).isEqualTo("旧子");

        ArgumentCaptor<SkillEntity> captor = ArgumentCaptor.forClass(SkillEntity.class);
        verify(skillMapper).updateById(captor.capture());
        SkillEntity saved = captor.getValue();
        assertThat(saved.getId()).isEqualTo(1L);
        assertThat(saved.getCreatedAt()).isEqualTo(created);
        assertThat(saved.getUpdatedAt()).isAfter(oldUpdated);
        assertThat(saved.getDescription()).isEqualTo("当用户要求制作汇报材料与演示文稿时使用");
        assertThat(saved.getWhenToUse()).isEqualTo("当用户要求制作汇报材料与演示文稿时使用");
        assertThat(saved.getWhenNotToUse()).isNull();
        assertThat(saved.getContent()).isEqualTo("old body");
        assertThat(saved.getMetadataJson()).isEqualTo("{\"source\":\"test\"}");
    }

    @Test
    void updateMetadataWithOnlyCategoryPreservesOtherFieldsAndExistingSubcategory() {
        LocalDateTime created = LocalDateTime.of(2026, 1, 2, 3, 4, 5);
        SkillEntity existing = entity("partial", "旧描述", "old body", "{\"k\":\"v\"}",
                "旧触发", "旧排除", "旧类", "旧子");
        existing.setCreatedAt(created);
        when(skillMapper.findByUserIdAndName(7L, "partial")).thenReturn(existing);

        Skill updated = registry.updateMetadata(7L, "partial",
                new SkillMetadataPatch(null, null, null, "研发", null)).orElseThrow();

        assertThat(updated.category()).isEqualTo("研发");
        assertThat(updated.subcategory()).isEqualTo("旧子");
        assertThat(updated.description()).isEqualTo("旧描述");
        assertThat(updated.content()).isEqualTo("old body");
        assertThat(updated.whenToUse()).isEqualTo("旧触发");
        assertThat(updated.whenNotToUse()).isEqualTo("旧排除");
        assertThat(updated.metadata()).containsEntry("k", "v");

        ArgumentCaptor<SkillEntity> captor = ArgumentCaptor.forClass(SkillEntity.class);
        verify(skillMapper).updateById(captor.capture());
        SkillEntity saved = captor.getValue();
        assertThat(saved.getCreatedAt()).isEqualTo(created);
        assertThat(saved.getDescription()).isEqualTo("旧描述");
        assertThat(saved.getContent()).isEqualTo("old body");
        assertThat(saved.getWhenToUse()).isEqualTo("旧触发");
        assertThat(saved.getWhenNotToUse()).isEqualTo("旧排除");
        assertThat(saved.getMetadataJson()).isEqualTo("{\"k\":\"v\"}");
        verify(skillMapper, never()).insert(any(SkillEntity.class));
    }

    @Test
    void updateMetadataSplitsCategoryShorthandOverridingExistingSubcategory() {
        SkillEntity existing = entity("shorthand", "旧描述", "body", null,
                "旧触发", null, "旧类", "旧子");
        existing.setCreatedAt(LocalDateTime.of(2026, 1, 1, 0, 0));
        when(skillMapper.findByUserIdAndName(7L, "shorthand")).thenReturn(existing);

        Skill updated = registry.updateMetadata(7L, "shorthand",
                new SkillMetadataPatch(null, null, null, "办公/演示文稿", null)).orElseThrow();

        assertThat(updated.category()).isEqualTo("办公");
        assertThat(updated.subcategory()).isEqualTo("演示文稿");
        assertThat(updated.description()).isEqualTo("旧描述");
        assertThat(updated.content()).isEqualTo("body");

        ArgumentCaptor<SkillEntity> captor = ArgumentCaptor.forClass(SkillEntity.class);
        verify(skillMapper).updateById(captor.capture());
        assertThat(captor.getValue().getCategory()).isEqualTo("办公");
        assertThat(captor.getValue().getSubcategory()).isEqualTo("演示文稿");
    }

    @Test
    void updateMetadataClearsCategoryAndSubcategoryToUncategorized() {
        SkillEntity existing = entity("legacy", "旧描述", "old body", null,
                "旧触发", "旧排除", "办公", "演示文稿");
        existing.setCreatedAt(LocalDateTime.of(2026, 1, 1, 0, 0));
        when(skillMapper.findByUserIdAndName(7L, "legacy")).thenReturn(existing);

        Skill updated = registry.updateMetadata(7L, "legacy",
                new SkillMetadataPatch(null, null, null, "", "")).orElseThrow();

        assertThat(updated.category()).isEqualTo("未分类");
        assertThat(updated.subcategory()).isEqualTo("未分类");
        assertThat(updated.whenToUse()).isEqualTo("旧触发");
        assertThat(updated.whenNotToUse()).isEqualTo("旧排除");

        ArgumentCaptor<SkillEntity> captor = ArgumentCaptor.forClass(SkillEntity.class);
        verify(skillMapper).updateById(captor.capture());
        assertThat(captor.getValue().getCategory()).isEqualTo("未分类");
        assertThat(captor.getValue().getSubcategory()).isEqualTo("未分类");
    }

    @Test
    void updateMetadataClearingWhenToUseFallsBackToCurrentDescription() {
        SkillEntity existing = entity("fallback", "现有描述", "body", null,
                "旧触发", null, "旧类", "旧子");
        existing.setCreatedAt(LocalDateTime.of(2026, 1, 1, 0, 0));
        when(skillMapper.findByUserIdAndName(7L, "fallback")).thenReturn(existing);

        Skill updated = registry.updateMetadata(7L, "fallback",
                new SkillMetadataPatch(null, "", null, null, null)).orElseThrow();

        assertThat(updated.whenToUse()).isEqualTo("现有描述");
        ArgumentCaptor<SkillEntity> captor = ArgumentCaptor.forClass(SkillEntity.class);
        verify(skillMapper).updateById(captor.capture());
        assertThat(captor.getValue().getWhenToUse()).isEqualTo("现有描述");
    }

    @Test
    void updateMetadataAllowsEmptyDescriptionAndKeepsWhenToUseWhenNotProvided() {
        SkillEntity existing = entity("desc", "旧描述", "body", null,
                "旧触发", null, "旧类", "旧子");
        existing.setCreatedAt(LocalDateTime.of(2026, 1, 1, 0, 0));
        when(skillMapper.findByUserIdAndName(7L, "desc")).thenReturn(existing);

        Skill updated = registry.updateMetadata(7L, "desc",
                new SkillMetadataPatch("", null, null, null, null)).orElseThrow();

        assertThat(updated.description()).isEmpty();
        assertThat(updated.whenToUse()).isEqualTo("旧触发");
        assertThat(updated.content()).isEqualTo("body");
    }

    @Test
    void updateMetadataReturnsEmptyForMissingOrOtherUsersSkillWithoutWriting() {
        when(skillMapper.findByUserIdAndName(7L, "missing")).thenReturn(null);
        when(skillMapper.findByUserIdAndName(8L, "owned-by-7")).thenReturn(null);

        assertThat(registry.updateMetadata(7L, "missing",
                new SkillMetadataPatch("新描述", null, null, "研发", "后端"))).isEmpty();
        assertThat(registry.updateMetadata(8L, "owned-by-7",
                new SkillMetadataPatch(null, null, null, "研发", "后端"))).isEmpty();
        assertThat(registry.updateMetadata(7L, "   ",
                new SkillMetadataPatch(null, null, null, "研发", "后端"))).isEmpty();
        verify(skillMapper, never()).updateById(any(SkillEntity.class));
        verify(skillMapper, never()).insert(any(SkillEntity.class));
    }

    @Test
    void updateMetadataIsVisibleThroughListAndGetSkill() {
        LocalDateTime created = LocalDateTime.of(2026, 2, 3, 4, 5, 6);
        SkillEntity stored = entity("stateful", "旧描述", "stateful body", "{\"source\":\"db\"}",
                "旧触发", "旧排除", "旧类", "旧子");
        stored.setCreatedAt(created);
        stored.setUpdatedAt(LocalDateTime.of(2026, 2, 4, 0, 0));
        when(skillMapper.findByUserIdAndName(7L, "stateful")).thenAnswer(invocation -> stored);
        when(skillMapper.findByUserIdOrderByNameAsc(7L)).thenAnswer(invocation -> List.of(stored));
        doAnswer(invocation -> {
            SkillEntity updated = invocation.getArgument(0);
            stored.setId(updated.getId());
            stored.setDescription(updated.getDescription());
            stored.setContent(updated.getContent());
            stored.setMetadataJson(updated.getMetadataJson());
            stored.setWhenToUse(updated.getWhenToUse());
            stored.setWhenNotToUse(updated.getWhenNotToUse());
            stored.setCategory(updated.getCategory());
            stored.setSubcategory(updated.getSubcategory());
            stored.setCreatedAt(updated.getCreatedAt());
            stored.setUpdatedAt(updated.getUpdatedAt());
            return 1;
        }).when(skillMapper).updateById(any(SkillEntity.class));

        registry.updateMetadata(7L, "stateful", new SkillMetadataPatch(
                "当用户需要更新技能分类时使用", "当用户需要更新技能分类时使用",
                "闲聊时不要使用", "研发", "后端"));

        Skill listed = registry.listSkills(7L).get(0);
        Skill fetched = registry.getSkill(7L, "stateful").orElseThrow();
        assertThat(listed.description()).isEqualTo("当用户需要更新技能分类时使用");
        assertThat(listed.whenToUse()).isEqualTo("当用户需要更新技能分类时使用");
        assertThat(listed.whenNotToUse()).isEqualTo("闲聊时不要使用");
        assertThat(listed.category()).isEqualTo("研发");
        assertThat(listed.subcategory()).isEqualTo("后端");
        assertThat(fetched.category()).isEqualTo("研发");
        assertThat(fetched.subcategory()).isEqualTo("后端");
        assertThat(fetched.content()).isEqualTo("stateful body");
        assertThat(fetched.metadata()).containsEntry("source", "db");
        assertThat(stored.getCreatedAt()).isEqualTo(created);
        assertThat(stored.getContent()).isEqualTo("stateful body");
        assertThat(stored.getMetadataJson()).isEqualTo("{\"source\":\"db\"}");
    }

    @Test
    void listSkillsReadsV2ColumnsAndFallsBackToLegacyMetadataAndDescription() {
        SkillEntity v2 = entity("new-skill", "新描述", "new body", null,
                "当用户需要新技能时使用", "不适用时不要使用", "办公", "演示文稿");
        SkillEntity legacyMetadata = entity("meta-skill", "旧描述", "meta body",
                "{\"when_to_use\":\"来自 metadata 的触发\",\"when_not_to_use\":\"来自 metadata 的排除\","
                        + "\"category\":\"研发/后端\",\"subcategory\":\"接口\"}",
                null, null, null, null);
        SkillEntity legacyOnlyDescription = entity("old-skill", "负责整理纪要", "old body",
                null, null, null, null, null);
        when(skillMapper.findByUserIdOrderByNameAsc(7L))
                .thenReturn(List.of(v2, legacyMetadata, legacyOnlyDescription));

        List<Skill> skills = registry.listSkills(7L);

        assertThat(skills).hasSize(3);
        Skill newSkill = skills.get(0);
        assertThat(newSkill.whenToUse()).isEqualTo("当用户需要新技能时使用");
        assertThat(newSkill.whenNotToUse()).isEqualTo("不适用时不要使用");
        assertThat(newSkill.category()).isEqualTo("办公");
        assertThat(newSkill.subcategory()).isEqualTo("演示文稿");
        assertThat(newSkill.isSystemSkill()).isFalse();

        Skill metaSkill = skills.get(1);
        assertThat(metaSkill.whenToUse()).isEqualTo("来自 metadata 的触发");
        assertThat(metaSkill.whenNotToUse()).isEqualTo("来自 metadata 的排除");
        assertThat(metaSkill.category()).isEqualTo("研发");
        assertThat(metaSkill.subcategory()).isEqualTo("接口");

        Skill oldSkill = skills.get(2);
        assertThat(oldSkill.whenToUse()).isEqualTo("负责整理纪要");
        assertThat(oldSkill.whenNotToUse()).isNull();
        assertThat(oldSkill.category()).isEqualTo("未分类");
        assertThat(oldSkill.subcategory()).isEqualTo("未分类");
    }

    @Test
    void listSkillsFallsBackWhenNewColumnsMissingAndMetadataHasNoAliases() {
        SkillEntity legacy = entity("legacy", "旧描述", "old body", "{\"foo\":\"bar\"}",
                null, null, null, null);
        when(skillMapper.findByUserIdOrderByNameAsc(7L)).thenReturn(List.of(legacy));

        Skill skill = registry.listSkills(7L).get(0);

        assertThat(skill.whenToUse()).isEqualTo("旧描述");
        assertThat(skill.whenNotToUse()).isNull();
        assertThat(skill.category()).isEqualTo("未分类");
        assertThat(skill.metadata()).containsEntry("foo", "bar");
    }

    @Test
    void listSkillsHandlesNullMapperResult() {
        when(skillMapper.findByUserIdOrderByNameAsc(7L)).thenReturn(null);
        assertThat(registry.listSkills(7L)).isEmpty();
    }

    @Test
    void listAvailableSkillsCombinesSystemAndUserWithUserOverride() {
        loadSystemSkills();
        SkillEntity userShared = entity("shared", "用户覆盖描述", "user body", null,
                "用户触发", null, "个人", "覆盖");
        SkillEntity userOnly = entity("user-only", "用户技能", "user only body", null,
                "用户触发", null, "个人", "工具");
        when(skillMapper.findByUserIdOrderByNameAsc(7L)).thenReturn(List.of(userShared, userOnly));

        List<Skill> available = registry.listAvailableSkills(7L);

        assertThat(available).extracting(Skill::name)
                .containsExactlyInAnyOrder("shared", "sys-only", "user-only");
        Skill shared = available.stream().filter(s -> s.name().equals("shared")).findFirst().orElseThrow();
        assertThat(shared.description()).isEqualTo("用户覆盖描述");
        assertThat(shared.isSystemSkill()).isFalse();
    }

    @Test
    void getAvailableSkillEnforcesUserOwnershipAndFallsBackToSystemSkill() {
        loadSystemSkills();
        when(skillMapper.findByUserIdAndName(7L, "user-skill")).thenReturn(
                entity("user-skill", "用户技能", "user body", null, "用户触发", null, "个人", "工具"));
        when(skillMapper.findByUserIdAndName(7L, "other-users-skill")).thenReturn(null);

        assertThat(registry.getAvailableSkill(7L, "user-skill"))
                .isPresent()
                .get()
                .extracting(Skill::content)
                .isEqualTo("user body");
        assertThat(registry.getAvailableSkill(7L, "sys-only"))
                .isPresent()
                .get()
                .extracting(Skill::name)
                .isEqualTo("sys-only");
        assertThat(registry.getAvailableSkill(7L, "other-users-skill")).isEmpty();
        assertThat(registry.getAvailableSkill(7L, "  ")).isEmpty();
        assertThat(registry.getAvailableSkill(7L, "missing")).isEmpty();
    }

    @Test
    void getAllContentsRemainsAsLegacyCompatibilityMethodButOnlySystemSkills() {
        loadSystemSkills();
        when(skillMapper.findByUserIdOrderByNameAsc(7L)).thenReturn(List.of(
                entity("user-skill", "用户技能", "user body", null, null, null, null, null)));

        assertThat(registry.getAllContents())
                .containsExactlyInAnyOrder("SYSTEM_SHARED_CONTENT", "SYSTEM_ONLY_CONTENT");
        assertThat(registry.listAvailableSkills(7L)).hasSize(3);
    }
}
