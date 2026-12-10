package com.incidentlab.agent.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withResourceNotFound;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.incidentlab.agent.observability.TempoClient.Span;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class TempoClientTest {

    private final RestClient.Builder builder = RestClient.builder().baseUrl("http://tempo");
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
    private final TempoClient client = new TempoClient(builder.build());

    @Test
    void convertsBase64IdsToHex() {
        assertThat(TempoClient.toHex("xtOe4jcxqqI=")).isEqualTo("c6d39ee23731aaa2");
        assertThat(TempoClient.toHex("c6d39ee23731aaa2")).isEqualTo("c6d39ee23731aaa2");
    }

    @Test
    void parsesOtlpJsonTrace() {
        server.expect(requestTo("http://tempo/api/traces/0abc")).andRespond(withSuccess("""
                {"batches":[{"resource":{"attributes":[{"key":"service.name","value":{"stringValue":"inventory-service"}}]},
                  "scopeSpans":[{"spans":[
                    {"traceId":"COky6zNXcfbgKKla0GdtVQ==","spanId":"xtOe4jcxqqI=","name":"POST /inventory/reserve",
                     "kind":"SPAN_KIND_SERVER","startTimeUnixNano":"1000000","endTimeUnixNano":"3506000000",
                     "attributes":[{"key":"http.response.status_code","value":{"intValue":"200"}}],"status":{}},
                    {"traceId":"COky6zNXcfbgKKla0GdtVQ==","spanId":"AAAAAAAAAAE=","parentSpanId":"xtOe4jcxqqI=",
                     "name":"SELECT inventory.stock_movement","kind":"SPAN_KIND_CLIENT",
                     "startTimeUnixNano":"2000000","endTimeUnixNano":"3000000",
                     "events":[{"name":"exception","attributes":[{"key":"exception.type","value":{"stringValue":"java.sql.SQLException"}}]}],
                     "status":{"code":"STATUS_CODE_ERROR","message":"boom"}}]}]}]}
                """, MediaType.APPLICATION_JSON));

        List<Span> spans = client.getTrace("0abc").orElseThrow();

        assertThat(spans).hasSize(2);
        Span root = spans.get(0);
        assertThat(root.spanId()).isEqualTo("c6d39ee23731aaa2");
        assertThat(root.parentSpanId()).isNull();
        assertThat(root.service()).isEqualTo("inventory-service");
        assertThat(root.kind()).isEqualTo("SERVER");
        assertThat(root.durationMs()).isEqualTo(3505.0);
        assertThat(root.attributes()).containsEntry("http.response.status_code", "200");
        Span child = spans.get(1);
        assertThat(child.parentSpanId()).isEqualTo("c6d39ee23731aaa2");
        assertThat(child.error()).isTrue();
        assertThat(child.statusMessage()).isEqualTo("boom");
        assertThat(child.events().get(0).attributes()).containsEntry("exception.type", "java.sql.SQLException");
    }

    @Test
    void unknownTraceIsEmpty() {
        server.expect(requestTo("http://tempo/api/traces/dead")).andRespond(withResourceNotFound());
        assertThat(client.getTrace("dead")).isEmpty();
    }
}
