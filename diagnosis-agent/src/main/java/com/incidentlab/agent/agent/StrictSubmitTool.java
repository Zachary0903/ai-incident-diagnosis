package com.incidentlab.agent.agent;

import com.incidentlab.agent.tools.ToolRegistry;
import java.io.IOException;
import okhttp3.Interceptor;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okio.Buffer;
import org.springframework.ai.anthropic.http.okhttp.AnthropicHttpClientBuilderCustomizer;
import org.springframework.ai.anthropic.http.okhttp.SpringAiAnthropicHttpClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Turns on Claude's strict tool use for {@value ToolRegistry#SUBMIT}, so the API only lets the
 * model produce arguments that match the schema. Without it, Claude often sent the nested
 * {@code root_causes} array as a piece of text, and the diagnosis had to be submitted twice.
 *
 * <p>Spring AI 2.1 has no setting for this: it sends a tool's name, description, properties and
 * required list, but neither {@code strict} nor the top-level {@code additionalProperties: false}
 * that strict mode needs. Both are added here, to the outgoing request. Remove this class once
 * Spring AI can send them itself.
 *
 * <p>The other tools stay as they are. Their arguments are flat and have not been malformed. The
 * change is the same on every request, so the prompt cache stays valid. Only the Anthropic client
 * picks up this bean; a run on Ollama still relies on {@link ToolRegistry}'s validation alone.
 */
@Component
public class StrictSubmitTool implements AnthropicHttpClientBuilderCustomizer, Interceptor {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Override
    public void customize(SpringAiAnthropicHttpClient.Builder builder) {
        builder.interceptor(this);
    }

    @Override
    public Response intercept(Chain chain) throws IOException {
        Request request = chain.request();
        RequestBody body = request.body();
        if (body == null || !request.url().encodedPath().endsWith("/v1/messages")) {
            return chain.proceed(request);
        }
        Buffer buffer = new Buffer();
        body.writeTo(buffer);
        byte[] strict = withStrictSubmit(buffer.readByteArray());
        return chain.proceed(request.newBuilder()
                .method(request.method(), RequestBody.create(strict, body.contentType()))
                .build());
    }

    static byte[] withStrictSubmit(byte[] requestJson) {
        JsonNode root = JSON.readTree(requestJson);
        for (JsonNode tool : root.path("tools")) {
            if (tool instanceof ObjectNode submit && ToolRegistry.SUBMIT.equals(tool.path("name").asString(""))) {
                submit.put("strict", true);
                if (submit.path("input_schema") instanceof ObjectNode schema) {
                    schema.put("additionalProperties", false);
                }
            }
        }
        return JSON.writeValueAsBytes(root);
    }
}
