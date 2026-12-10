package com.incidentlab.agent.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.queryParam;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withBadRequest;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class LokiClientTest {

    private final RestClient.Builder builder = RestClient.builder().baseUrl("http://loki");
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
    private final LokiClient client = new LokiClient(builder.build());
    private final TimeWindow window = new TimeWindow(Instant.parse("2026-11-24T00:10:00Z"), Instant.parse("2026-11-24T00:20:00Z"));

    @Test
    void mergesStreamLabelsAndStructuredMetadataNewestFirst() {
        // braces, quotes and '=' inside the LogQL value must be percent-encoded, not treated as URI template syntax
        server.expect(queryParam("query", "%7Bservice_name%3D%22order-service%22%7D"))
                .andExpect(header("X-Loki-Response-Encoding-Flags", "categorize-labels"))
                .andRespond(withSuccess("""
                        {"status":"success","data":{"resultType":"streams","result":[
                          {"stream":{"service_name":"order-service"},
                           "values":[
                             ["1795479000000000000","older",{"structuredMetadata":{"detected_level":"warn"}}],
                             ["1795479060000000000","Unhandled error",{"structuredMetadata":{
                                 "detected_level":"error","scope_name":"com.x.Handler",
                                 "exception_type":"java.lang.NullPointerException","trace_id":"abc123"}}]]}]}}
                        """, MediaType.APPLICATION_JSON));

        List<LokiClient.LogEntry> entries = client.query("{service_name=\"order-service\"}", window, 10);

        assertThat(entries).hasSize(2);
        LokiClient.LogEntry newest = entries.get(0);
        assertThat(newest.line()).isEqualTo("Unhandled error");
        assertThat(newest.service()).isEqualTo("order-service");
        assertThat(newest.level()).isEqualTo("error");
        assertThat(newest.exceptionType()).isEqualTo("java.lang.NullPointerException");
        assertThat(newest.traceId()).isEqualTo("abc123");
        assertThat(newest.timestamp()).isEqualTo(Instant.ofEpochSecond(1795479060));
        server.verify();
    }

    @Test
    void rejectedQueryBecomesReadableError() {
        server.expect(queryParam("limit", "10"))
                .andRespond(withBadRequest().body("parse error at line 1, col 2: syntax error"));

        assertThatThrownBy(() -> client.query("{oops", window, 10))
                .isInstanceOf(BackendQueryException.class)
                .hasMessageContaining("HTTP 400")
                .hasMessageContaining("syntax error");
    }
}
