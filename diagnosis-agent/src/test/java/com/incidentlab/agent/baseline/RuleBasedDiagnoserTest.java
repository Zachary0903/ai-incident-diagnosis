package com.incidentlab.agent.baseline;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.incidentlab.agent.agent.RunLog;
import com.incidentlab.agent.observability.LokiClient;
import com.incidentlab.agent.observability.LokiClient.LogEntry;
import com.incidentlab.agent.observability.PrometheusClient;
import com.incidentlab.agent.observability.PrometheusClient.Sample;
import com.incidentlab.agent.observability.PrometheusClient.Series;
import com.incidentlab.agent.observability.TempoClient;
import com.incidentlab.agent.observability.TempoClient.Span;
import com.incidentlab.agent.observability.TempoClient.TraceSummary;
import com.incidentlab.agent.observability.TimeWindow;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class RuleBasedDiagnoserTest {

    private static final Instant START = Instant.parse("2026-11-24T00:10:00Z");
    private static final TimeWindow WINDOW = new TimeWindow(START, START.plusSeconds(600));

    private final PrometheusClient prometheus = mock(PrometheusClient.class);
    private final LokiClient loki = mock(LokiClient.class);
    private final TempoClient tempo = mock(TempoClient.class);
    private final RuleBasedDiagnoser rules = new RuleBasedDiagnoser(prometheus, loki, tempo);

    /** Healthy for five minutes, then broken. */
    private static Series step(Map<String, String> labels, double before, double after) {
        List<Sample> samples = new ArrayList<>();
        for (int s = 0; s <= 600; s += 15) {
            samples.add(new Sample(START.plusSeconds(s), s < 300 ? before : after));
        }
        return new Series(labels, samples);
    }

    private void metric(String promqlPart, Series... series) {
        when(prometheus.queryRange(contains(promqlPart), any(), any())).thenReturn(List.of(series));
    }

    private JsonNode topCause(String symptom) {
        RunLog run = rules.diagnose("x", symptom, WINDOW);
        assertThat(run.error()).isNull();
        return run.diagnosis().path("root_causes").path(0);
    }

    @Test
    void healthyWindowGivesNoDiagnosis() {
        metric("state=\"used\"", step(Map.of("service_name", "order-service"), 1, 1));
        metric("connections_max", step(Map.of("service_name", "order-service"), 10, 10));
        metric("consumergroup_lag", step(Map.of("consumergroup", "notification-service", "topic", "order-created"), 0, 3));

        RunLog run = rules.diagnose("x", "orders fail", WINDOW);

        assertThat(run.status()).isEqualTo(RunLog.Status.NO_DIAGNOSIS);
        assertThat(run.diagnosis()).isNull();
    }

    @Test
    void newExceptionIsBlamedOnItsFirstAppFrameAndTheChangeBeforeIt() {
        when(loki.metricRange(anyString(), any(), any())).thenReturn(List.of(
                step(Map.of("service_name", "order-service", "exception_type", "java.lang.NullPointerException"), 0, 4)));
        when(loki.query(contains("NullPointerException"), any(), anyInt())).thenReturn(List.of(new LogEntry(START.plusSeconds(400),
                Map.of("service_name", "order-service", "exception_stacktrace", "java.lang.NullPointerException\n"
                        + "\tat java.base/java.util.Objects.requireNonNull(Objects.java:1)\n"
                        + "\tat com.incidentlab.order.Pricing.quote(Pricing.java:53)\n"), "Unhandled error")));
        when(loki.query(contains("deployments"), any(), anyInt())).thenReturn(List.of(
                new LogEntry(START.plusSeconds(290), Map.of("service_name", "order-service"), "Deployed 1.8.0"),
                new LogEntry(START.plusSeconds(295), Map.of("service_name", "inventory-service"), "Applied V12")));

        JsonNode cause = topCause("Some orders fail with 500");

        assertThat(cause.path("component").asString()).isEqualTo("order.Pricing.quote(Pricing.java:53)");
        assertThat(cause.path("category").asString()).isEqualTo("code-regression");
        assertThat(cause.path("confidence").asString()).isEqualTo("high");
        assertThat(cause.path("cause").asString()).contains("Deployed 1.8.0").doesNotContain("V12");
    }

    @Test
    void slowEndpointIsTracedToTheQueryAndNotBlamedOnTheCaller() {
        metric("http_server_request_duration_seconds_bucket",
                step(Map.of("service_name", "order-service", "http_request_method", "POST", "http_route", "/orders"), 0.05, 0.9),
                step(Map.of("service_name", "inventory-service", "http_request_method", "POST", "http_route", "/inventory/reserve"), 0.03, 0.8));
        metric("http_client_request_duration_seconds_count",
                step(Map.of("service_name", "order-service", "server_address", "inventory-service"), 5, 5));
        when(tempo.search(contains("inventory-service"), any(), anyInt()))
                .thenReturn(List.of(new TraceSummary("t1", "order-service", "POST /orders", START.plusSeconds(500), 900)));
        when(tempo.getTrace("t1")).thenReturn(Optional.of(List.of(
                span("a", null, "POST /inventory/reserve", "SERVER", 800, Map.of()),
                span("b", "a", "SELECT incidentlab.stock_movement", "CLIENT", 700, Map.of("db.statement", "select count(*) from stock_movement where sku=?")))));

        RunLog run = rules.diagnose("x", "Orders are slow", WINDOW);

        assertThat(run.diagnosis().path("root_causes")).hasSize(1);
        JsonNode cause = run.diagnosis().path("root_causes").path(0);
        assertThat(cause.path("service").asString()).isEqualTo("inventory-service");
        assertThat(cause.path("category").asString()).isEqualTo("database");
        assertThat(cause.path("cause").asString()).contains("stock_movement").contains("index");
    }

    @Test
    void symptomDecidesBetweenUnrelatedFindings() {
        when(loki.metricRange(anyString(), any(), any())).thenReturn(List.of(
                step(Map.of("service_name", "order-service", "exception_type", "java.lang.NullPointerException"), 0, 4)));
        metric("consumergroup_lag", step(Map.of("consumergroup", "notification-service", "topic", "order-created"), 0, 900));

        assertThat(topCause("Some orders fail with 500").path("service").asString()).isEqualTo("order-service");
        assertThat(topCause("Confirmation emails arrive late").path("service").asString()).isEqualTo("notification-service");
    }

    @Test
    void backendErrorIsReportedNotThrown() {
        when(prometheus.queryRange(anyString(), any(), any())).thenThrow(new IllegalStateException("down"));
        assertThat(rules.diagnose("x", "y", WINDOW).status()).isEqualTo(RunLog.Status.FAILED);
    }

    private static Span span(String id, String parent, String name, String kind, long ms, Map<String, String> attributes) {
        return new Span(id, parent, "inventory-service", name, kind, 0, ms * 1_000_000, false, "", attributes, List.of());
    }
}
