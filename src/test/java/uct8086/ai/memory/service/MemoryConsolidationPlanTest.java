package uct8086.ai.memory.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.env.MockEnvironment;
import uct8086.ai.auth.mapper.UserMapper;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.core.cost.CostTracker;
import uct8086.ai.persistence.MessageMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import uct8086.ai.memory.context.ConsolidationPlan;
import uct8086.ai.memory.context.MemoryContextSelector;
import uct8086.ai.memory.support.MemorySanitizer;

class MemoryConsolidationPlanTest {

    private HarnessProperties properties;
    private MemoryConsolidationService service;

    @BeforeEach
    void setUp() {
        properties = new HarnessProperties();
        ObjectMapper objectMapper = JsonMapper.builder().findAndAddModules().build();
        MemoryService memoryService = mock(MemoryService.class);
        MemorySanitizer sanitizer = new MemorySanitizer();
        service = new MemoryConsolidationService(
                mock(UserMapper.class), mock(MessageMapper.class), memoryService,
                mock(ChatModel.class), mock(StringRedisTemplate.class), objectMapper,
                properties, mock(CostTracker.class), sanitizer,
                new MemoryContextSelector(memoryService, sanitizer, objectMapper, properties),
                mock(MemoryProfileService.class),
                new MockEnvironment().withProperty("spring.ai.openai.chat.options.model", "deepseek-v4-pro"));
    }

    @Test
    void parsesObjectPlanWithAllOperationsAndFieldNormalization() {
        String json = """
                {
                  "operations": [
                    {"op":"add","category":"fact","content":" 用户偏好中文 ","kind":"preference","importance":9,"reason":"r1"},
                    {"op":"UPDATE","targetId":"m1","content":"更新后的内容","importance":"2"},
                    {"op":"merge","targetIds":["m1","m2","m1"],"content":"合并内容","kind":"summary"},
                    {"op":"SUPERSEDE","targetId":"m3","content":"替代内容"},
                    {"op":"SKIP","targetId":"m4","reason":"重复"},
                    {"op":"DELETE","targetId":"m5","content":"未知操作"},
                    {"op":"ADD","content":"   "},
                    {"op":"ADD","content":"无 kind","kind":"bogus"}
                  ],
                  "profileSummary": {
                    "content":"用户档案：姓名：张三",
                    "importance":7,
                    "sourceMemoryIds":["f1","f2","f1"],
                    "reason":"合并"
                  }
                }
                """;

        ConsolidationPlan plan = service.parseConsolidationPlan(json);

        assertThat(plan.operations()).hasSize(6);
        ConsolidationPlan.MemoryOperation add = plan.operations().get(0);
        assertThat(add.op()).isEqualTo("ADD");
        assertThat(add.content()).isEqualTo("用户偏好中文");
        assertThat(add.kind()).isEqualTo("preference");
        assertThat(add.importance()).isEqualTo(5);
        ConsolidationPlan.MemoryOperation update = plan.operations().get(1);
        assertThat(update.op()).isEqualTo("UPDATE");
        assertThat(update.targetId()).isEqualTo("m1");
        assertThat(update.importance()).isEqualTo(2);
        assertThat(update.category()).isNull();
        ConsolidationPlan.MemoryOperation merge = plan.operations().get(2);
        assertThat(merge.op()).isEqualTo("MERGE");
        assertThat(merge.targetIds()).containsExactly("m1", "m2");
        assertThat(merge.kind()).isEqualTo("summary");
        ConsolidationPlan.MemoryOperation skip = plan.operations().get(4);
        assertThat(skip.op()).isEqualTo("SKIP");
        assertThat(skip.content()).isNull();
        // Unknown "bogus" kind is dropped (apply layer defaults ADD to fact).
        assertThat(plan.operations().get(5).kind()).isNull();

        assertThat(plan.profileSummary()).isNotNull();
        assertThat(plan.profileSummary().content()).isEqualTo("用户档案：姓名：张三");
        assertThat(plan.profileSummary().importance()).isEqualTo(5);
        assertThat(plan.profileSummary().sourceMemoryIds()).containsExactly("f1", "f2");
    }

    @Test
    void treatsLegacyArrayAsAddOperations() {
        String legacy = """
                [
                  {"category":"preference","content":"用户偏好用中文回答","kind":"preference","importance":4},
                  {"category":"profile","content":"用户的技术栈是 Java 21","kind":"fact","importance":"3"}
                ]
                """;

        ConsolidationPlan plan = service.parseConsolidationPlan(legacy);

        assertThat(plan.operations()).hasSize(2);
        assertThat(plan.operations()).allMatch(op -> "ADD".equals(op.op()));
        assertThat(plan.operations().get(0).category()).isEqualTo("preference");
        assertThat(plan.operations().get(0).importance()).isEqualTo(4);
        assertThat(plan.operations().get(1).importance()).isEqualTo(3);
        assertThat(plan.profileSummary()).isNull();
    }

    @Test
    void parsesJsonInsideMarkdownFencesAndSurroundingText() {
        String fenced = """
                说明文字
                ```json
                {"operations":[{"op":"ADD","content":"围栏内记忆"}],"profileSummary":null}
                ```
                """;

        ConsolidationPlan plan = service.parseConsolidationPlan(fenced);

        assertThat(plan.operations()).hasSize(1);
        assertThat(plan.operations().get(0).content()).isEqualTo("围栏内记忆");
    }

    @Test
    void invalidOrWrongShapeDegradesToEmptyPlan() {
        assertThat(service.parseConsolidationPlan("[{not: valid json}]").isEmpty()).isTrue();
        assertThat(service.parseConsolidationPlan("null").isEmpty()).isTrue();
        assertThat(service.parseConsolidationPlan("\"just a string\"").isEmpty()).isTrue();
        assertThat(service.parseConsolidationPlan("").isEmpty()).isTrue();
        assertThat(service.parseConsolidationPlan("{\"operations\":\"bad\"}").isEmpty()).isTrue();
    }

    @Test
    void capsOperationsReasonAndProfileSummaryFields() {
        properties.getMemory().setConsolidationMaxOperations(2);
        properties.getMemory().setProfileSummaryMaxFacts(2);
        String longReason = "x".repeat(300);
        String longSummary = "档案".repeat(1500);
        String json = """
                {"operations":[
                  {"op":"ADD","content":"a","reason":"%s"},
                  {"op":"ADD","content":"b"},
                  {"op":"ADD","content":"c"}
                ],"profileSummary":{"content":"%s","sourceMemoryIds":["1","2","3","4"]}}
                """.formatted(longReason, longSummary);

        ConsolidationPlan plan = service.parseConsolidationPlan(json);

        assertThat(plan.operations()).hasSize(2);
        assertThat(plan.operations().get(0).reason()).hasSize(200);
        assertThat(plan.profileSummary().content()).hasSize(2000);
        assertThat(plan.profileSummary().sourceMemoryIds()).containsExactly("1", "2");
    }
}
