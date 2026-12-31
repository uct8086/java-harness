package uct8086.ai.core.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import uct8086.ai.common.enums.PermissionMode;
import uct8086.ai.common.enums.ToolCategory;
import uct8086.ai.common.enums.ToolErrorType;
import uct8086.ai.common.model.ToolExecutionContext;
import uct8086.ai.common.model.ToolResult;
import uct8086.ai.core.config.HarnessProperties;
import uct8086.ai.core.engine.HarnessToolCallbackAdapter;
import uct8086.ai.core.engine.PermissionAwareToolCallback;
import uct8086.ai.core.hook.HookManager;
import uct8086.ai.core.permission.DefaultPermissionChecker;
import uct8086.ai.core.tools.BashTool;
import uct8086.ai.core.tools.FileWriteTool;
import uct8086.ai.core.tools.GlobTool;
import uct8086.ai.core.tools.GrepTool;
import uct8086.ai.core.tools.FileReadTool;
import uct8086.ai.memory.tool.MemoryForgetTool;
import uct8086.ai.memory.tool.MemorySaveTool;
import uct8086.ai.memory.tool.MemorySearchTool;
import uct8086.ai.memory.service.MemoryService;
import uct8086.ai.rag.tool.KnowledgeReadTool;
import uct8086.ai.rag.tool.KnowledgeSearchTool;
import uct8086.ai.rag.knowledge.KnowledgeService;
import uct8086.ai.rag.wiki.KnowledgeWikiService;
import uct8086.ai.rag.tool.WikiReadTool;
import uct8086.ai.rag.tool.WikiSearchTool;
import uct8086.ai.sandbox.SandboxCommand;
import uct8086.ai.sandbox.SandboxCommandResult;
import uct8086.ai.sandbox.SandboxCommandRunner;
import uct8086.ai.core.session.SessionManager;
import uct8086.ai.skills.tool.SkillLoadTool;
import uct8086.ai.skills.service.SkillRegistry;
import uct8086.ai.skills.retrieval.SkillRetriever;
import uct8086.ai.skills.tool.SkillSearchTool;

/**
 * Verifies strict tool JSON schemas (output + validation) and business validation:
 * invalid input returns VALIDATION without executing the tool; built-in/memory/skill/
 * knowledge/wiki tools are covered; unknown/MCP tools keep permissive compatibility.
 */
class ToolSchemaValidationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static ToolExecutionContext auto(Path workDir) {
        return new ToolExecutionContext("s1", workDir, PermissionMode.AUTO);
    }

    private static DefaultToolExecutionService service(ToolRegistry registry, HarnessProperties props) {
        return new DefaultToolExecutionService(registry, new DefaultPermissionChecker(props),
                new HookManager(), props, new ToolInvocationJournalService(props),
                new ToolSchemaValidator(), ToolRetryPolicy.from(props));
    }

    private static void assertStrictObjectSchema(String schema, String... requiredFields)
            throws Exception {
        assertThat(schema).isNotBlank();
        JsonNode node = MAPPER.readTree(schema);
        assertThat(node.get("type").asText()).isEqualTo("object");
        assertThat(node.get("additionalProperties").asBoolean()).isFalse();
        List<String> required = new ArrayList<>();
        if (node.get("required") != null) {
            node.get("required").forEach(n -> required.add(n.asText()));
        }
        if (requiredFields.length > 0) {
            assertThat(required).contains(requiredFields);
        }
    }

    // ------------------------------------------------------------ schema output

    @Test
    void builtInToolSchemasAreStrictAndExposedByAdapter() throws Exception {
        SandboxCommandRunner noopRunner = new SandboxCommandRunner() {
            @Override
            public String mode() {
                return "process";
            }

            @Override
            public SandboxCommandResult execute(SandboxCommand command) {
                return SandboxCommandResult.success("", 0, false, "process");
            }
        };
        BashTool bash = new BashTool(noopRunner);
        FileReadTool read = new FileReadTool();
        FileWriteTool write = new FileWriteTool();
        GlobTool glob = new GlobTool();
        GrepTool grep = new GrepTool();

        assertStrictObjectSchema(bash.inputSchema(), "command");
        assertStrictObjectSchema(read.inputSchema(), "path");
        assertStrictObjectSchema(write.inputSchema(), "path", "content");
        assertStrictObjectSchema(glob.inputSchema(), "pattern");
        assertStrictObjectSchema(grep.inputSchema(), "pattern");
        assertThat(bash.inputSchema()).contains("\"minimum\":1").contains("\"maximum\":600");
        assertThat(read.inputSchema()).contains("\"max_lines\"");
        assertThat(write.inputSchema()).contains("\"append\"").contains("\"type\":\"boolean\"");
        assertThat(glob.inputSchema()).contains("\"max_results\"").contains("\"maximum\":5000");
        assertThat(grep.inputSchema()).contains("\"file_pattern\"");

        ToolExecutionService executionService = mock(ToolExecutionService.class);
        HarnessToolCallbackAdapter adapter = new HarnessToolCallbackAdapter(
                bash, executionService, auto(Path.of(".")));
        ToolDefinition definition = adapter.getToolDefinition();
        assertThat(definition.name()).isEqualTo("bash");
        assertThat(definition.inputSchema()).isEqualTo(bash.inputSchema());
        assertStrictObjectSchema(definition.inputSchema(), "command");
    }

    @Test
    void memorySkillKnowledgeWikiSchemasDeclareKeysAndRejectUnknownFields() throws Exception {
        HarnessProperties props = new HarnessProperties();
        SessionManager sessions = mock(SessionManager.class);
        MemoryService memoryService = mock(MemoryService.class);
        SkillRegistry skillRegistry = mock(SkillRegistry.class);
        SkillRetriever skillRetriever = mock(SkillRetriever.class);
        KnowledgeService knowledgeService = mock(KnowledgeService.class);
        KnowledgeWikiService wikiService = mock(KnowledgeWikiService.class);

        HarnessTool[] tools = {
                new MemorySaveTool(memoryService, sessions, props),
                new MemorySearchTool(memoryService, sessions, props),
                new MemoryForgetTool(memoryService, sessions, props),
                new SkillLoadTool(skillRegistry, sessions, props),
                new SkillSearchTool(skillRegistry, skillRetriever, sessions, props),
                new KnowledgeSearchTool(knowledgeService, sessions, props,
                        mock(StringRedisTemplate.class)),
                new KnowledgeReadTool(knowledgeService, sessions, props),
                new WikiSearchTool(wikiService, sessions, props),
                new WikiReadTool(wikiService, sessions, props)
        };
        ToolSchemaValidator validator = new ToolSchemaValidator();
        for (HarnessTool tool : tools) {
            assertStrictObjectSchema(tool.inputSchema());
        }
        assertStrictObjectSchema(new MemorySaveTool(memoryService, sessions, props).inputSchema(),
                "content");
        assertThat(new MemorySaveTool(memoryService, sessions, props).inputSchema())
                .contains("\"enum\":[\"fact\",\"preference\",\"rule\",\"summary\"]")
                .contains("\"minimum\":1").contains("\"maximum\":5");
        assertStrictObjectSchema(new MemorySearchTool(memoryService, sessions, props).inputSchema(),
                "query");
        assertThat(new MemorySearchTool(memoryService, sessions, props).inputSchema())
                .contains("\"maximum\":20");
        assertStrictObjectSchema(new MemoryForgetTool(memoryService, sessions, props).inputSchema());
        assertStrictObjectSchema(new SkillLoadTool(skillRegistry, sessions, props).inputSchema(),
                "name");
        assertThat(new SkillLoadTool(skillRegistry, sessions, props).inputSchema())
                .contains("\"maxLength\":128");
        assertStrictObjectSchema(new SkillSearchTool(skillRegistry, skillRetriever, sessions, props)
                .inputSchema(), "query");
        assertStrictObjectSchema(new KnowledgeSearchTool(knowledgeService, sessions, props,
                mock(StringRedisTemplate.class)).inputSchema(), "query");
        assertStrictObjectSchema(new KnowledgeReadTool(knowledgeService, sessions, props)
                .inputSchema());
        assertStrictObjectSchema(new WikiSearchTool(wikiService, sessions, props).inputSchema(),
                "query");
        assertStrictObjectSchema(new WikiReadTool(wikiService, sessions, props).inputSchema());

        // Model-supplied server-side identity fields are not accepted.
        ToolSchemaValidator.ValidationResult extra = validator.validate(
                new MemorySearchTool(memoryService, sessions, props).inputSchema(),
                Map.of("query", "q", "userId", 999));
        assertThat(extra.valid()).isFalse();
        assertThat(extra.message()).contains("userId");

        // anyOf required-alt: memory_forget accepts id or fact, rejects neither.
        assertThat(validator.validate("""
                {"type":"object","properties":{"id":{"type":"string"},"fact":{"type":"string"}},
                "anyOf":[{"required":["id"]},{"required":["fact"]}],"additionalProperties":false}
                """, Map.of("id", "m1")).valid()).isTrue();
        assertThat(validator.validate("""
                {"type":"object","properties":{"id":{"type":"string"},"fact":{"type":"string"}},
                "anyOf":[{"required":["id"]},{"required":["fact"]}],"additionalProperties":false}
                """, Map.of()).valid()).isFalse();
    }

    @Test
    void unknownCustomToolAndMcpSchemaStayPermissive() {
        HarnessTool custom = new AbstractTool("custom_tool", "no schema",
                ToolCategory.META, true) {
            @Override
            protected ToolResult doExecute(Map<String, Object> arguments,
                                           ToolExecutionContext context) {
                return ToolResult.success("ok");
            }
        };
        ToolExecutionService executionService = mock(ToolExecutionService.class);
        HarnessToolCallbackAdapter adapter = new HarnessToolCallbackAdapter(
                custom, executionService, auto(Path.of(".")));
        assertThat(adapter.getToolDefinition().inputSchema())
                .contains("\"additionalProperties\": true");

        ToolCallback mcp = mock(ToolCallback.class);
        String mcpSchema = "{\"type\":\"object\",\"properties\":{\"x\":{\"type\":\"string\"}},"
                + "\"required\":[\"x\"],\"additionalProperties\":false}";
        org.mockito.Mockito.when(mcp.getToolDefinition()).thenReturn(ToolDefinition.builder()
                .name("mcp_demo").description("demo").inputSchema(mcpSchema).build());
        PermissionAwareToolCallback wrapped = new PermissionAwareToolCallback(
                mcp, new DefaultPermissionChecker(new HarnessProperties()),
                auto(Path.of(".")));
        assertThat(wrapped.getToolDefinition().inputSchema()).isEqualTo(mcpSchema);

        ToolSchemaValidator validator = new ToolSchemaValidator();
        assertThat(validator.validate(null, Map.of("anything", 1)).valid()).isTrue();
        assertThat(validator.validate("{}", Map.of("anything", 1)).valid()).isTrue();
    }

    // ------------------------------------------------------- validator details

    @Test
    void validatorReportsMissingTypeEnumRangeUnknownAndAnyOf() {
        ToolSchemaValidator validator = new ToolSchemaValidator();
        String schema = ToolSchemas.bash();

        assertThat(validator.validate(schema, Map.of("command", "echo hi")).valid()).isTrue();
        assertThat(validator.validate(schema, Map.of()).message())
                .contains("Missing required argument: command");
        assertThat(validator.validate(schema, Map.of("command", 123)).message())
                .contains("must be of type string");
        assertThat(validator.validate(schema, Map.of("command", "x", "unknown", 1)).message())
                .contains("Unknown argument: unknown");
        assertThat(validator.validate(schema, Map.of("command", "x", "timeout", 0)).message())
                .contains("must be >= 1");
        assertThat(validator.validate(schema, Map.of("command", "x", "timeout", 601)).message())
                .contains("must be <= 600");
        assertThat(validator.validate(schema, Map.of("command", "x", "timeout", 1.5)).message())
                .contains("must be of type integer");
        assertThat(validator.validate(
                "{\"type\":\"object\",\"properties\":{\"k\":{\"type\":\"string\","
                        + "\"enum\":[\"a\",\"b\"]}}}",
                Map.of("k", "c")).message()).contains("must be one of [a, b]");
    }

    @Test
    void validationFailureDoesNotExecuteTool() {
        HarnessProperties props = new HarnessProperties();
        ToolRegistry registry = new ToolRegistry();
        AtomicInteger executions = new AtomicInteger();
        HarnessTool probe = new AbstractTool("probe_schema", "schema probe",
                ToolCategory.META, true) {
            @Override
            public String inputSchema() {
                return """
                        {"type":"object","properties":{\
                        "query":{"type":"string","minLength":1},\
                        "limit":{"type":"integer","minimum":1,"maximum":10}},\
                        "required":["query"],"additionalProperties":false}""";
            }

            @Override
            protected ToolResult doExecute(Map<String, Object> arguments,
                                           ToolExecutionContext context) {
                executions.incrementAndGet();
                return ToolResult.success("executed");
            }
        };
        registry.register(probe);
        DefaultToolExecutionService service = service(registry, props);

        List<Map<String, Object>> invalidArgs = List.of(
                Map.of(),
                Map.of("query", 42),
                Map.of("query", "q", "extra", "x"),
                Map.of("query", "q", "limit", 99),
                Map.of("query", "q", "limit", "3")
        );
        for (Map<String, Object> args : invalidArgs) {
            ToolResult result = service.execute("probe_schema", args, auto(Path.of(".")));
            assertThat(result.isError()).as("args %s", args).isTrue();
            assertThat(result.errorType()).isEqualTo(ToolErrorType.VALIDATION);
            assertThat(result.output()).contains("Invalid arguments for tool 'probe_schema'");
        }
        assertThat(executions.get()).isZero();

        ToolResult ok = service.execute("probe_schema",
                Map.of("query", "q", "limit", 3), auto(Path.of(".")));
        assertThat(ok.isError()).isFalse();
        assertThat(ok.output()).isEqualTo("executed");
        assertThat(executions.get()).isEqualTo(1);
    }

    // ------------------------------------------------------ business validation

    @Test
    void bashBusinessValidationRejectsBlankNulAndOutOfRangeTimeout() {
        HarnessProperties props = new HarnessProperties();
        AtomicReference<SandboxCommand> captured = new AtomicReference<>();
        SandboxCommandRunner runner = new SandboxCommandRunner() {
            @Override
            public String mode() {
                return "process";
            }

            @Override
            public SandboxCommandResult execute(SandboxCommand command) {
                captured.set(command);
                return SandboxCommandResult.success("ok", 0, false, "process");
            }
        };
        BashTool bash = new BashTool(runner);
        ToolRegistry registry = new ToolRegistry();
        registry.register(bash);
        DefaultToolExecutionService service = service(registry, props);
        Path dir = Path.of(".");

        for (Map<String, Object> bad : List.<Map<String, Object>>of(
                Map.of("command", "   "),
                Map.of("command", "echo\u0000hi"),
                Map.of("command", "echo hi", "timeout", 0),
                Map.of("command", "echo hi", "timeout", 601),
                Map.of("command", "echo hi", "timeout", "10"))) {
            ToolResult result = service.execute("bash", bad, auto(dir));
            assertThat(result.isError()).as("args %s", bad).isTrue();
            assertThat(result.errorType()).isEqualTo(ToolErrorType.VALIDATION);
        }
        assertThat(captured.get()).isNull();

        ToolResult ok = service.execute("bash",
                Map.of("command", "echo hi", "timeout", 30), auto(dir));
        assertThat(ok.isError()).isFalse();
        assertThat(captured.get().timeoutSeconds()).isEqualTo(30);
    }

    @Test
    void writeFileRejectsOversizedContentAndInvalidPathWithoutWriting(@TempDir Path base)
            throws Exception {
        HarnessProperties props = new HarnessProperties();
        props.setFileWriteMaxBytes(10);
        FileWriteTool write = new FileWriteTool();
        ReflectionTestUtils.setField(write, "properties", props);
        ToolRegistry registry = new ToolRegistry();
        registry.register(write);
        DefaultToolExecutionService service = service(registry, props);

        ToolResult tooLarge = service.execute("write_file",
                Map.of("path", "big.txt", "content", "01234567890"), auto(base));
        assertThat(tooLarge.isError()).isTrue();
        assertThat(tooLarge.errorType()).isEqualTo(ToolErrorType.VALIDATION);
        assertThat(tooLarge.output()).contains("file-write-max-bytes");
        assertThat(Files.exists(base.resolve("big.txt"))).isFalse();

        ToolResult escape = service.execute("write_file",
                Map.of("path", "../escape.txt", "content", "x"), auto(base));
        assertThat(escape.isError()).isTrue();
        assertThat(escape.errorType()).isEqualTo(ToolErrorType.PERMISSION_DENIED);

        ToolResult control = service.execute("write_file",
                Map.of("path", "bad\u0000name.txt", "content", "x"), auto(base));
        assertThat(control.isError()).isTrue();
        assertThat(control.errorType()).isEqualTo(ToolErrorType.VALIDATION);
        assertThat(control.output()).contains("Invalid path");
    }

    @Test
    void globAndGrepRejectInvalidRangesAndEscapingPatterns(@TempDir Path base) throws Exception {
        HarnessProperties props = new HarnessProperties();
        ToolRegistry registry = new ToolRegistry();
        registry.register(new GlobTool());
        registry.register(new GrepTool());
        registry.register(new FileReadTool());
        DefaultToolExecutionService service = service(registry, props);
        Files.writeString(base.resolve("a.txt"), "needle");

        assertThat(service.execute("glob", Map.of("pattern", "*", "max_results", 0), auto(base))
                .errorType()).isEqualTo(ToolErrorType.VALIDATION);
        assertThat(service.execute("glob", Map.of("pattern", "*", "max_results", 5001), auto(base))
                .errorType()).isEqualTo(ToolErrorType.VALIDATION);
        assertThat(service.execute("glob", Map.of("pattern", "../**"), auto(base))
                .errorType()).isEqualTo(ToolErrorType.PERMISSION_DENIED);
        assertThat(service.execute("grep", Map.of("pattern", "["), auto(base))
                .errorType()).isEqualTo(ToolErrorType.VALIDATION);
        assertThat(service.execute("grep", Map.of("pattern", "needle", "max_results", -1), auto(base))
                .errorType()).isEqualTo(ToolErrorType.VALIDATION);
        assertThat(service.execute("read_file",
                Map.of("path", "a.txt", "max_lines", 0), auto(base))
                .errorType()).isEqualTo(ToolErrorType.VALIDATION);

        ToolResult read = service.execute("read_file", Map.of("path", "a.txt"), auto(base));
        assertThat(read.isError()).isFalse();
        assertThat(read.output()).isEqualTo("needle");
    }
}
