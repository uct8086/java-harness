package uct8086.ai.core.tool;


/**
 * Central strict JSON Schema definitions for built-in / memory / skill / knowledge /
 * wiki tools. Schemas are used both for the model-facing tool definition and for
 * pre-execution validation in {@code DefaultToolExecutionService}.
 *
 * <p>Tools without an entry here (orchestration/MCP/custom tools) keep the permissive
 * {@code additionalProperties:true} schema for backward compatibility.
 */
public final class ToolSchemas {

    private ToolSchemas() {
    }

    public static String bash() {
        return """
                {"type":"object","properties":{\
                "command":{"type":"string","minLength":1,"description":"Shell command to execute"},\
                "timeout":{"type":"integer","minimum":1,"maximum":600,"description":"Timeout in seconds (default 120)"}},\
                "required":["command"],"additionalProperties":false}""";
    }

    public static String readFile() {
        return """
                {"type":"object","properties":{\
                "path":{"type":"string","minLength":1,"description":"Path inside the workspace"},\
                "max_lines":{"type":"integer","minimum":1,"maximum":10000,"description":"Maximum lines (default 2000)"}},\
                "required":["path"],"additionalProperties":false}""";
    }

    public static String writeFile() {
        return """
                {"type":"object","properties":{\
                "path":{"type":"string","minLength":1,"description":"Path inside the workspace"},\
                "content":{"type":"string","description":"Content to write"},\
                "append":{"type":"boolean","description":"Append instead of overwrite (default false)"}},\
                "required":["path","content"],"additionalProperties":false}""";
    }

    public static String glob() {
        return """
                {"type":"object","properties":{\
                "pattern":{"type":"string","minLength":1,"description":"Relative glob pattern"},\
                "max_results":{"type":"integer","minimum":1,"maximum":5000,"description":"Maximum results (default 200)"}},\
                "required":["pattern"],"additionalProperties":false}""";
    }

    public static String grep() {
        return """
                {"type":"object","properties":{\
                "pattern":{"type":"string","minLength":1,"description":"Regular expression to search for"},\
                "file_pattern":{"type":"string","minLength":1,"description":"Filename glob filter (default *)"},\
                "max_results":{"type":"integer","minimum":1,"maximum":5000,"description":"Maximum matches (default 100)"}},\
                "required":["pattern"],"additionalProperties":false}""";
    }

    public static String memorySave() {
        return """
                {"type":"object","properties":{\
                "content":{"type":"string","minLength":1,"description":"Fact/preference/rule to remember"},\
                "category":{"type":"string","description":"Memory category"},\
                "topic":{"type":"string","description":"Topic used as category fallback"},\
                "kind":{"type":"string","enum":["fact","preference","rule","summary"]},\
                "importance":{"type":"integer","minimum":1,"maximum":5}},\
                "required":["content"],"additionalProperties":false}""";
    }

    public static String memorySearch(int maxTopK) {
        int max = maxTopK > 0 ? maxTopK : 20;
        return """
                {"type":"object","properties":{\
                "query":{"type":"string","minLength":1,"description":"Search query"},\
                "topK":{"type":"integer","minimum":1,"maximum":%d},\
                "category":{"type":"string"},\
                "kind":{"type":"string","enum":["fact","preference","rule","summary"]}},\
                "required":["query"],"additionalProperties":false}""".formatted(max);
    }

    public static String memoryForget() {
        return """
                {"type":"object","properties":{\
                "id":{"type":"string","minLength":1,"description":"Memory id from memory_search"},\
                "fact":{"type":"string","minLength":1,"description":"Exact fact text to match"}},\
                "anyOf":[{"required":["id"]},{"required":["fact"]}],"additionalProperties":false}""";
    }

    public static String skillLoad() {
        return """
                {"type":"object","properties":{\
                "name":{"type":"string","minLength":1,"maxLength":128,"description":"Skill name"}},\
                "required":["name"],"additionalProperties":false}""";
    }

    public static String skillSearch(int maxTopK) {
        int max = maxTopK > 0 ? maxTopK : 20;
        return """
                {"type":"object","properties":{\
                "query":{"type":"string","minLength":1,"description":"Search query"},\
                "topK":{"type":"integer","minimum":1,"maximum":%d},\
                "category":{"type":"string","description":"Category or category/subcategory"}},\
                "required":["query"],"additionalProperties":false}""".formatted(max);
    }

    public static String knowledgeSearch(int maxTopK) {
        int max = maxTopK > 0 ? maxTopK : 20;
        return """
                {"type":"object","properties":{\
                "query":{"type":"string","minLength":1,"description":"Knowledge search query"},\
                "topK":{"type":"integer","minimum":1,"maximum":%d},\
                "collection":{"type":"string","description":"Optional collection filter"}},\
                "required":["query"],"additionalProperties":false}""".formatted(max);
    }

    public static String knowledgeRead() {
        return """
                {"type":"object","properties":{\
                "chunkId":{"type":"string","minLength":1,"description":"Chunk id from knowledge_search"},\
                "documentId":{"type":"string","minLength":1,"description":"Document id to read"}},\
                "anyOf":[{"required":["chunkId"]},{"required":["documentId"]}],"additionalProperties":false}""";
    }

    public static String wikiSearch(int maxTopK) {
        int max = maxTopK > 0 ? maxTopK : 10;
        return """
                {"type":"object","properties":{\
                "query":{"type":"string","minLength":1,"description":"Wiki search query"},\
                "topK":{"type":"integer","minimum":1,"maximum":%d}},\
                "required":["query"],"additionalProperties":false}""".formatted(max);
    }

    public static String wikiRead() {
        return """
                {"type":"object","properties":{\
                "wikiId":{"type":"string","minLength":1,"description":"Wiki page id"},\
                "title":{"type":"string","minLength":1,"description":"Exact wiki page title"}},\
                "anyOf":[{"required":["wikiId"]},{"required":["title"]}],"additionalProperties":false}""";
    }
}
