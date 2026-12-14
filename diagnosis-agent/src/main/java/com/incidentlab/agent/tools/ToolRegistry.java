package com.incidentlab.agent.tools;

import com.incidentlab.agent.observability.BackendQueryException;
import com.incidentlab.agent.observability.TimeWindow;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The tool set offered to the model as Spring AI {@link ToolCallback}s, in a fixed order, plus
 * dispatch and validation of tool calls.
 *
 * <p>{@value #SUBMIT} is the terminal tool: the agent loop ends when the model calls it with
 * valid input. With Claude its schema is enforced by the API (see {@code StrictSubmitTool}). Other
 * providers don't enforce it, and a schema can't express every rule, so {@link #validateDiagnosis}
 * still checks the input in code and the model gets a precise error to correct.
 */
@Component
public class ToolRegistry {

    public static final String SUBMIT = "submit_diagnosis";
    /** {@link ToolContext} key carrying the incident window when a callback is invoked by Spring AI. */
    public static final String WINDOW_CONTEXT_KEY = "incidentWindow";

    /** Fixed order: tool definitions lead the prompt, so they must be identical on every request. */
    static final List<String> ORDER = List.of("get_service_overview", "list_recent_changes", "search_logs",
            "get_stack_trace", "search_traces", "get_trace", "query_metrics", "list_metric_names");

    static final List<String> CATEGORIES = List.of("code-regression", "database", "resource-leak",
            "downstream-latency", "messaging", "configuration", "capacity", "infrastructure", "other");
    static final List<String> CONFIDENCE = List.of("high", "medium", "low");

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final Map<String, AgentTool> tools = new LinkedHashMap<>();
    private final List<ToolCallback> callbacks;

    public ToolRegistry(List<AgentTool> available) {
        Map<String, AgentTool> byName = new LinkedHashMap<>();
        available.forEach(t -> byName.put(t.name(), t));
        for (String name : ORDER) {
            AgentTool t = byName.remove(name);
            if (t == null) {
                throw new IllegalStateException("missing tool bean " + name);
            }
            tools.put(name, t);
        }
        if (!byName.isEmpty()) {
            throw new IllegalStateException("tools not in ToolRegistry.ORDER: " + byName.keySet());
        }
        List<ToolCallback> list = new ArrayList<>();
        tools.values().forEach(t -> list.add(new Callback(
                definition(t.name(), t.description(), t.inputProperties(), t.requiredInputs()), this)));
        list.add(new Callback(submitDefinition(), this));
        this.callbacks = Collections.unmodifiableList(list);
    }

    /** All tools, {@value #SUBMIT} last, for {@code ChatOptions.toolCallbacks(...)}. */
    public List<ToolCallback> callbacks() {
        return callbacks;
    }

    public Map<String, AgentTool> tools() {
        return Collections.unmodifiableMap(tools);
    }

    /** Runs a tool call; failures become error results the model can react to. */
    public ToolOutcome execute(String name, JsonNode input, TimeWindow incident) {
        if (SUBMIT.equals(name)) {
            List<String> problems = validateDiagnosis(input);
            return problems.isEmpty() ? new ToolOutcome("Diagnosis received.", false)
                    : new ToolOutcome("Invalid diagnosis, fix and call " + SUBMIT + " again: " + String.join("; ", problems), true);
        }
        AgentTool tool = tools.get(name);
        if (tool == null) {
            // models occasionally vary letter case; accept an unambiguous match
            tool = tools.values().stream().filter(t -> t.name().equalsIgnoreCase(name)).findFirst().orElse(null);
        }
        if (tool == null) {
            return new ToolOutcome("Unknown tool '" + name + "'. Available: " + String.join(", ", tools.keySet())
                    + ", " + SUBMIT + ".", true);
        }
        try {
            return new ToolOutcome(tool.execute(new ToolInput(input, incident)), false);
        } catch (IllegalArgumentException | BackendQueryException e) {
            return new ToolOutcome("Error: " + e.getMessage(), true);
        } catch (RuntimeException e) {
            return new ToolOutcome("Error: " + e.getClass().getSimpleName() + ": " + e.getMessage(), true);
        }
    }

    /** Parses tool-call arguments; malformed JSON becomes an error the model sees. */
    public static JsonNode parseArguments(String arguments) {
        if (arguments == null || arguments.isBlank()) {
            return JSON.createObjectNode();
        }
        return JSON.readTree(arguments);
    }

    /** Problems with a {@value #SUBMIT} input; empty if it is valid. */
    static List<String> validateDiagnosis(JsonNode d) {
        List<String> problems = new ArrayList<>();
        if (d == null || !d.isObject()) {
            return List.of("input must be a JSON object");
        }
        if (!d.path("summary").isString() || d.path("summary").asString().isBlank()) {
            problems.add("'summary' must be a non-empty string");
        }
        JsonNode causes = d.path("root_causes");
        if (!causes.isArray() || causes.isEmpty() || causes.size() > 3) {
            problems.add("'root_causes' must be an array of 1 to 3 objects");
        } else {
            for (int i = 0; i < causes.size(); i++) {
                JsonNode rc = causes.get(i);
                String at = "root_causes[" + i + "]";
                for (String field : List.of("service", "component", "cause")) {
                    if (!rc.path(field).isString() || rc.path(field).asString().isBlank()) {
                        problems.add(at + "." + field + " must be a non-empty string");
                    }
                }
                if (!rc.path("rank").canConvertToInt()) {
                    problems.add(at + ".rank must be an integer");
                }
                if (!CATEGORIES.contains(rc.path("category").asString(""))) {
                    problems.add(at + ".category must be one of " + CATEGORIES);
                }
                if (!CONFIDENCE.contains(rc.path("confidence").asString(""))) {
                    problems.add(at + ".confidence must be one of " + CONFIDENCE);
                }
                if (!rc.path("evidence").isArray() || rc.path("evidence").isEmpty()) {
                    problems.add(at + ".evidence must be a non-empty array of strings");
                }
            }
        }
        if (!d.path("recommended_actions").isArray()) {
            problems.add("'recommended_actions' must be an array of strings");
        }
        return problems;
    }

    static ToolDefinition definition(String name, String description, Map<String, Object> properties, List<String> required) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", required);
        schema.put("additionalProperties", false);
        return ToolDefinition.builder()
                .name(name)
                .description(description)
                .inputSchema(JSON.writeValueAsString(schema))
                .build();
    }

    static ToolDefinition submitDefinition() {
        Map<String, Object> rootCause = Schemas.object("One root-cause hypothesis.", Schemas.props(
                "rank", Schemas.integer("1 = most likely."),
                "service", Schemas.string("Service where the root cause lives; may differ from the service showing errors."),
                "component", Schemas.string("Most specific location: class/method, query, index, connection pool, "
                        + "external dependency, config key or feature flag."),
                "category", Schemas.enumOf("Kind of root cause.", CATEGORIES.toArray(String[]::new)),
                "cause", Schemas.string("The causal mechanism, from trigger to symptom, in 1-3 sentences."),
                "confidence", Schemas.enumOf("How strongly the evidence supports this hypothesis.", CONFIDENCE.toArray(String[]::new)),
                "evidence", Schemas.arrayOf("Specific observations from the tools, each with numbers, times, "
                        + "trace ids or log messages.", Schemas.string("One observation."))));
        return definition(SUBMIT,
                "Submits the final diagnosis and ends the investigation. Call it exactly once, after investigating, "
                        + "with 1-3 root-cause hypotheses ranked by likelihood.",
                Schemas.props(
                        "summary", Schemas.string("2-4 sentences: what users experience, the most likely root cause, and since when."),
                        "root_causes", Schemas.arrayOf("Ranked hypotheses, most likely first.", rootCause),
                        "recommended_actions", Schemas.arrayOf("Immediate mitigation first, then the fix.",
                                Schemas.string("One action."))),
                List.of("summary", "root_causes", "recommended_actions"));
    }

    public record ToolOutcome(String content, boolean error) {
    }

    /**
     * Adapts a tool to Spring AI. The diagnosis loop dispatches calls itself (so it can record
     * them and stop on {@value #SUBMIT}); {@link #call(String, ToolContext)} also lets the tools
     * run under Spring AI's own tool execution, given the incident window in the tool context.
     */
    private record Callback(ToolDefinition definition, ToolRegistry registry) implements ToolCallback {

        @Override
        public ToolDefinition getToolDefinition() {
            return definition;
        }

        @Override
        public String call(String toolInput) {
            throw new IllegalStateException(definition.name() + " needs the incident window; call it with a ToolContext "
                    + "holding '" + WINDOW_CONTEXT_KEY + "'");
        }

        @Override
        public String call(String toolInput, ToolContext context) {
            Object window = context == null ? null : context.getContext().get(WINDOW_CONTEXT_KEY);
            if (!(window instanceof TimeWindow w)) {
                return call(toolInput);
            }
            return registry.execute(definition.name(), parseArguments(toolInput), w).content();
        }
    }
}
