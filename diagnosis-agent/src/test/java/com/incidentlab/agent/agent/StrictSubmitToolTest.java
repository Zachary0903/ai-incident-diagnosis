package com.incidentlab.agent.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.incidentlab.agent.tools.ToolRegistry;
import com.incidentlab.agent.tools.ToolRegistryTestSupport;
import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.anthropic.AnthropicChatModel;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.anthropic.autoconfigure.AnthropicChatAutoConfiguration;
import org.springframework.ai.model.tool.autoconfigure.ToolCallingAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/** Sends real Spring AI requests to a local fake of the Claude API and checks the JSON it receives. */
class StrictSubmitToolTest {

    private static final String REPLY = """
            {"id":"msg_1","type":"message","role":"assistant","model":"claude-sonnet-5-5",
             "content":[{"type":"text","text":"ok"}],"stop_reason":"end_turn","stop_sequence":null,
             "usage":{"input_tokens":1,"output_tokens":1}}""";

    private final ObjectMapper mapper = new ObjectMapper();
    private final List<String> received = new ArrayList<>();
    private HttpServer server;

    @BeforeEach
    void startServer() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            received.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] reply = REPLY.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, reply.length);
            exchange.getResponseBody().write(reply);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    /** One request through the auto-configured chat model, the way the agent makes it. */
    private JsonNode send(Class<?>... beans) {
        ToolRegistry registry = new ToolRegistry(ToolRegistryTestSupport.allTools());
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(ToolCallingAutoConfiguration.class, AnthropicChatAutoConfiguration.class))
                .withUserConfiguration(beans)
                .withPropertyValues("spring.ai.model.chat=anthropic", "spring.ai.anthropic.api-key=test",
                        "spring.ai.anthropic.base-url=http://localhost:" + server.getAddress().getPort())
                .run(context -> {
                    AnthropicChatModel model = context.getBean(AnthropicChatModel.class);
                    model.call(new Prompt(List.of(new SystemMessage("system"), new UserMessage("café → hi")),
                            ModelProvider.of(model, DiagnosisAgentTest.PROPS).options(registry.callbacks())));
                });
        assertThat(received).hasSize(1);
        return mapper.readTree(received.remove(0));
    }

    @Test
    void submitToolIsSentAsStrictAndNothingElseChanges() {
        JsonNode plain = send();
        JsonNode strict = send(StrictSubmitTool.class);

        int last = strict.path("tools").size() - 1;
        JsonNode submit = strict.path("tools").path(last);
        assertThat(submit.path("name").asString()).isEqualTo(ToolRegistry.SUBMIT);
        assertThat(submit.path("strict").asBoolean(false)).isTrue();
        // strict mode needs every object closed, nested ones included
        JsonNode schema = submit.path("input_schema");
        assertThat(schema.path("additionalProperties").asBoolean(true)).isFalse();
        assertThat(schema.path("properties").path("root_causes").path("items").path("additionalProperties").asBoolean(true)).isFalse();

        ((ObjectNode) submit).remove("strict");
        ((ObjectNode) schema).remove("additionalProperties");
        assertThat(strict).isEqualTo(plain);
    }

    @Test
    void requestsWithoutTheToolAreUntouched() {
        String json = "{\"model\":\"m\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";

        assertThat(new String(StrictSubmitTool.withStrictSubmit(json.getBytes(StandardCharsets.UTF_8)), StandardCharsets.UTF_8))
                .isEqualTo(json);
    }
}
