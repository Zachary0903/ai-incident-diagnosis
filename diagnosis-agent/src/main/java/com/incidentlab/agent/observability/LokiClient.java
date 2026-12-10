package com.incidentlab.agent.observability;

import tools.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

/**
 * Loki {@code query_range} for log streams.
 *
 * <p>The OTel Java agent stores most of a log record (level, logger, exception type/message/stack
 * trace, trace id) as structured metadata, not in the log line. The
 * {@code categorize-labels} response flag returns that metadata next to each line, and
 * {@link LogEntry#fields()} merges it with the stream labels.
 */
@Component
public class LokiClient {

    private final RestClient loki;

    public LokiClient(@Qualifier("lokiRestClient") RestClient loki) {
        this.loki = loki;
    }

    /** Runs a LogQL log query and returns matching entries, newest first. */
    public List<LogEntry> query(String logql, TimeWindow window, int limit) {
        JsonNode body = call(() -> loki.get()
                .uri("/loki/api/v1/query_range?query={q}&start={s}&end={e}&limit={l}&direction=backward",
                        Map.of("q", logql, "s", window.startNanos(), "e", window.endNanos(), "l", limit))
                .header("X-Loki-Response-Encoding-Flags", "categorize-labels")
                .retrieve()
                .body(JsonNode.class));

        List<LogEntry> entries = new ArrayList<>();
        for (JsonNode stream : body.path("data").path("result")) {
            Map<String, String> labels = new LinkedHashMap<>();
            stream.path("stream").properties().forEach(f -> labels.put(f.getKey(), f.getValue().asString()));
            for (JsonNode value : stream.path("values")) {
                Map<String, String> fields = new LinkedHashMap<>(labels);
                JsonNode extra = value.path(2);
                extra.path("structuredMetadata").properties().forEach(f -> fields.put(f.getKey(), f.getValue().asString()));
                extra.path("parsed").properties().forEach(f -> fields.put(f.getKey(), f.getValue().asString()));
                entries.add(new LogEntry(fromNanos(value.path(0).asString()), fields, value.path(1).asString()));
            }
        }
        entries.sort(Comparator.comparing(LogEntry::timestamp).reversed());
        return entries;
    }

    /**
     * Runs a LogQL metric query (e.g. {@code count_over_time}) as a range query. Unlike
     * {@link #query}, this is not capped by a line limit, so counts are exact.
     */
    public List<PrometheusClient.Series> metricRange(String logql, TimeWindow window, java.time.Duration step) {
        JsonNode body = call(() -> loki.get()
                .uri("/loki/api/v1/query_range?query={q}&start={s}&end={e}&step={st}",
                        Map.of("q", logql, "s", window.startNanos(), "e", window.endNanos(),
                                "st", Math.max(1, step.toSeconds()) + "s"))
                .retrieve()
                .body(JsonNode.class));
        List<PrometheusClient.Series> result = new ArrayList<>();
        for (JsonNode s : body.path("data").path("result")) {
            Map<String, String> labels = new java.util.TreeMap<>();
            s.path("metric").properties().forEach(f -> labels.put(f.getKey(), f.getValue().asString()));
            List<PrometheusClient.Sample> samples = new ArrayList<>();
            for (JsonNode v : s.path("values")) {
                samples.add(new PrometheusClient.Sample(Instant.ofEpochMilli(Math.round(v.path(0).asDouble() * 1000)),
                        Double.parseDouble(v.path(1).asString())));
            }
            result.add(new PrometheusClient.Series(labels, samples));
        }
        return result;
    }

    private static Instant fromNanos(String nanos) {
        long n = Long.parseLong(nanos);
        return Instant.ofEpochSecond(n / 1_000_000_000L, n % 1_000_000_000L);
    }

    private static JsonNode call(Supplier<JsonNode> request) {
        try {
            JsonNode body = request.get();
            if (body == null) {
                throw new BackendQueryException("Loki returned an empty response");
            }
            return body;
        } catch (RestClientResponseException e) {
            throw new BackendQueryException("Loki rejected the query (HTTP " + e.getStatusCode().value() + "): "
                    + e.getResponseBodyAsString().strip(), e);
        } catch (ResourceAccessException e) {
            throw new BackendQueryException("Loki is unreachable or timed out: " + e.getMessage(), e);
        }
    }

    /** One log record; {@code fields} holds stream labels plus structured metadata. */
    public record LogEntry(Instant timestamp, Map<String, String> fields, String line) {

        public String field(String name) {
            String v = fields.get(name);
            return v == null || v.isBlank() ? null : v;
        }

        public String service() {
            return field("service_name");
        }

        public String level() {
            String v = field("detected_level");
            return v == null ? "unknown" : v;
        }

        public String logger() {
            return field("scope_name");
        }

        public String exceptionType() {
            return field("exception_type");
        }

        public String exceptionMessage() {
            return field("exception_message");
        }

        public String stackTrace() {
            return field("exception_stacktrace");
        }

        public String traceId() {
            return field("trace_id");
        }
    }
}
