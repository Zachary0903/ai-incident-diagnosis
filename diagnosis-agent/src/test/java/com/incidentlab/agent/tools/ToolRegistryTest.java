package com.incidentlab.agent.tools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.incidentlab.agent.observability.LokiClient;
import com.incidentlab.agent.observability.PrometheusClient;
import com.incidentlab.agent.observability.TempoClient;
import com.incidentlab.agent.observability.TimeWindow;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class ToolRegistryTest {

    private static final TimeWindow WINDOW = new TimeWindow(Instant.parse("2026-11-24T00:10:00Z"), Instant.parse("2026-11-24T00:20:00Z"));
    private final ObjectMapper mapper = new ObjectMapper();

    static List<AgentTool> allTools() {
        LokiClient loki = mock(LokiClient.class);
        PrometheusClient prometheus = mock(PrometheusClient.class);
        TempoClient tempo = mock(TempoClient.class);
        return List.of(new ServiceOverviewTool(prometheus), new QueryMetricsTool(prometheus), new ListMetricNamesTool(prometheus),
                new SearchLogsTool(loki), new StackTraceTool(loki), new RecentChangesTool(loki),
                new SearchTracesTool(tempo), new GetTraceTool(tempo));
    }

    private static List<String> names(ToolRegistry r) {
        return r.callbacks().stream().map(c -> c.getToolDefinition().name()).toList();
    }

    @Test
    void callbacksHaveFixedOrderWhateverTheBeanOrder() {
        List<AgentTool> shuffled = new ArrayList<>(allTools());
        Collections.reverse(shuffled);

        List<String> expected = new ArrayList<>(ToolRegistry.ORDER);
        expected.add(ToolRegistry.SUBMIT);
        assertThat(names(new ToolRegistry(shuffled))).containsExactlyElementsOf(expected);
        // identical schemas byte for byte: tool definitions lead the prompt, so this keeps the cache valid
        assertThat(new ToolRegistry(allTools()).callbacks().stream().map(c -> c.getToolDefinition().inputSchema()).toList())
                .isEqualTo(new ToolRegistry(shuffled).callbacks().stream().map(c -> c.getToolDefinition().inputSchema()).toList());
    }

    @Test
    void everySchemaIsAClosedObject() {
        for (ToolCallback c : new ToolRegistry(allTools()).callbacks()) {
            JsonNode schema = mapper.readTree(c.getToolDefinition().inputSchema());
            assertThat(schema.path("type").asString()).as(c.getToolDefinition().name()).isEqualTo("object");
            assertThat(schema.path("additionalProperties").asBoolean(true)).as(c.getToolDefinition().name()).isFalse();
            assertThat(c.getToolDefinition().description()).as(c.getToolDefinition().name()).isNotBlank();
        }
    }

    @Test
    void submitSchemaRequiresRankedEvidenceBackedCauses() {
        JsonNode schema = mapper.readTree(ToolRegistry.submitDefinition().inputSchema());
        assertThat(schema.path("required").toString()).isEqualTo("[\"summary\",\"root_causes\",\"recommended_actions\"]");
        JsonNode item = schema.path("properties").path("root_causes").path("items");
        assertThat(item.path("required").toString())
                .isEqualTo("[\"rank\",\"service\",\"component\",\"category\",\"cause\",\"confidence\",\"evidence\"]");
        assertThat(item.path("additionalProperties").asBoolean(true)).isFalse();
    }

    @Test
    void diagnosisValidationExplainsEveryProblem() {
        JsonNode bad = mapper.readTree("""
                {"summary":"","root_causes":[{"rank":"first","service":"x","component":"","category":"bugs",
                  "cause":"y","confidence":"sure","evidence":[]}]}""");

        assertThat(ToolRegistry.validateDiagnosis(bad)).containsExactly(
                "'summary' must be a non-empty string",
                "root_causes[0].component must be a non-empty string",
                "root_causes[0].rank must be an integer",
                "root_causes[0].category must be one of " + ToolRegistry.CATEGORIES,
                "root_causes[0].confidence must be one of [high, medium, low]",
                "root_causes[0].evidence must be a non-empty array of strings",
                "'recommended_actions' must be an array of strings");
        assertThat(ToolRegistry.validateDiagnosis(mapper.readTree("[]"))).containsExactly("input must be a JSON object");
    }

    @Test
    void unknownToolsAndBadInputBecomeErrorResults() {
        ToolRegistry registry = new ToolRegistry(allTools());
        JsonNode empty = mapper.readTree("{}");

        ToolRegistry.ToolOutcome unknown = registry.execute("read_minds", empty, WINDOW);
        assertThat(unknown.error()).isTrue();
        assertThat(unknown.content()).contains("Unknown tool").contains("search_logs");

        ToolRegistry.ToolOutcome missing = registry.execute("Get_Trace", empty, WINDOW);   // case-insensitive match
        assertThat(missing.error()).isTrue();
        assertThat(missing.content()).isEqualTo("Error: 'trace_id' is required");

        assertThat(registry.execute(ToolRegistry.SUBMIT, empty, WINDOW).content()).startsWith("Invalid diagnosis");
    }

    @Test
    void callbacksRunUnderSpringAiWhenGivenTheIncidentWindow() {
        ToolCallback getTrace = new ToolRegistry(allTools()).callbacks().get(ToolRegistry.ORDER.indexOf("get_trace"));

        assertThat(getTrace.call("{}", new ToolContext(Map.of(ToolRegistry.WINDOW_CONTEXT_KEY, WINDOW))))
                .isEqualTo("Error: 'trace_id' is required");
        assertThatThrownBy(() -> getTrace.call("{}")).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(ToolRegistry.WINDOW_CONTEXT_KEY);
    }

    @Test
    void emptyArgumentsMeanNoInput() {
        assertThat(ToolRegistry.parseArguments("").isObject()).isTrue();
        assertThat(ToolRegistry.parseArguments(null).isEmpty()).isTrue();
    }
}
