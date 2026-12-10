package com.incidentlab.agent.observability;

import tools.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

/** Tempo HTTP API: TraceQL search and full-trace retrieval (OTLP JSON). */
@Component
public class TempoClient {

    private static final Pattern HEX = Pattern.compile("[0-9a-fA-F]+");

    private final RestClient tempo;

    public TempoClient(@Qualifier("tempoRestClient") RestClient tempo) {
        this.tempo = tempo;
    }

    public List<TraceSummary> search(String traceql, TimeWindow window, int limit) {
        JsonNode body = call(() -> tempo.get()
                .uri("/api/search?q={q}&start={s}&end={e}&limit={l}&spss=1",
                        Map.of("q", traceql,
                                "s", window.start().getEpochSecond(),
                                "e", window.end().getEpochSecond(),
                                "l", limit))
                .retrieve()
                .body(JsonNode.class));

        List<TraceSummary> traces = new ArrayList<>();
        for (JsonNode t : body.path("traces")) {
            traces.add(new TraceSummary(
                    t.path("traceID").asString(),
                    t.path("rootServiceName").asString("<unknown>"),
                    t.path("rootTraceName").asString("<root span not yet received>"),
                    fromNanos(t.path("startTimeUnixNano").asLong()),
                    t.path("durationMs").asLong(0)));
        }
        return traces;
    }

    /** All spans of a trace in the order Tempo returns them, or empty if the trace is unknown. */
    public Optional<List<Span>> getTrace(String traceId) {
        JsonNode body;
        try {
            body = call(() -> tempo.get()
                    .uri("/api/traces/{id}", traceId)
                    .accept(MediaType.APPLICATION_JSON)
                    .retrieve()
                    .body(JsonNode.class));
        } catch (BackendQueryException e) {
            if (e.getCause() instanceof RestClientResponseException r
                    && r.getStatusCode().value() == HttpStatus.NOT_FOUND.value()) {
                return Optional.empty();
            }
            throw e;
        }

        List<Span> spans = new ArrayList<>();
        for (JsonNode batch : body.path("batches")) {
            String service = attributes(batch.path("resource").path("attributes")).getOrDefault("service.name", "<unknown>");
            JsonNode scopes = batch.has("scopeSpans") ? batch.path("scopeSpans") : batch.path("instrumentationLibrarySpans");
            for (JsonNode scope : scopes) {
                for (JsonNode s : scope.path("spans")) {
                    List<SpanEvent> events = new ArrayList<>();
                    for (JsonNode ev : s.path("events")) {
                        events.add(new SpanEvent(ev.path("name").asString(), attributes(ev.path("attributes"))));
                    }
                    JsonNode status = s.path("status");
                    spans.add(new Span(
                            toHex(s.path("spanId").asString()),
                            s.hasNonNull("parentSpanId") && !s.path("parentSpanId").asString().isEmpty()
                                    ? toHex(s.path("parentSpanId").asString()) : null,
                            service,
                            s.path("name").asString(),
                            s.path("kind").asString("SPAN_KIND_INTERNAL").replace("SPAN_KIND_", ""),
                            s.path("startTimeUnixNano").asLong(),
                            s.path("endTimeUnixNano").asLong(),
                            "STATUS_CODE_ERROR".equals(status.path("code").asString()),
                            status.path("message").asString(""),
                            attributes(s.path("attributes")),
                            events));
                }
            }
        }
        return spans.isEmpty() ? Optional.empty() : Optional.of(spans);
    }

    /** Tempo's OTLP JSON encodes ids as base64; search results and users use hex. */
    static String toHex(String id) {
        if (id.isEmpty() || (HEX.matcher(id).matches() && (id.length() == 16 || id.length() == 32))) {
            return id.toLowerCase();
        }
        return HexFormat.of().formatHex(Base64.getDecoder().decode(id));
    }

    private static Map<String, String> attributes(JsonNode list) {
        Map<String, String> out = new LinkedHashMap<>();
        for (JsonNode a : list) {
            out.put(a.path("key").asString(), anyValue(a.path("value")));
        }
        return out;
    }

    private static String anyValue(JsonNode v) {
        if (v.has("stringValue")) {
            return v.path("stringValue").asString();
        }
        if (v.has("intValue")) {
            return v.path("intValue").asString();
        }
        if (v.has("doubleValue")) {
            return v.path("doubleValue").asString();
        }
        if (v.has("boolValue")) {
            return v.path("boolValue").asString();
        }
        if (v.has("arrayValue")) {
            List<String> items = new ArrayList<>();
            v.path("arrayValue").path("values").forEach(i -> items.add(anyValue(i)));
            return String.join(" ", items);
        }
        return v.toString();
    }

    private static Instant fromNanos(long n) {
        return Instant.ofEpochSecond(n / 1_000_000_000L, n % 1_000_000_000L);
    }

    private static JsonNode call(Supplier<JsonNode> request) {
        try {
            JsonNode body = request.get();
            if (body == null) {
                throw new BackendQueryException("Tempo returned an empty response");
            }
            return body;
        } catch (RestClientResponseException e) {
            throw new BackendQueryException("Tempo rejected the request (HTTP " + e.getStatusCode().value() + "): "
                    + e.getResponseBodyAsString().strip(), e);
        } catch (ResourceAccessException e) {
            throw new BackendQueryException("Tempo is unreachable or timed out: " + e.getMessage(), e);
        }
    }

    public record TraceSummary(String traceId, String rootService, String rootName, Instant start, long durationMs) {
    }

    public record SpanEvent(String name, Map<String, String> attributes) {
    }

    public record Span(
            String spanId,
            String parentSpanId,
            String service,
            String name,
            String kind,
            long startNanos,
            long endNanos,
            boolean error,
            String statusMessage,
            Map<String, String> attributes,
            List<SpanEvent> events) {

        public double durationMs() {
            return (endNanos - startNanos) / 1_000_000.0;
        }
    }
}
