package com.incidentlab.agent.observability;

import tools.jackson.databind.JsonNode;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

/** Prometheus HTTP API: range queries and metric-name discovery. */
@Component
public class PrometheusClient {

    private final RestClient prometheus;

    public PrometheusClient(@Qualifier("prometheusRestClient") RestClient prometheus) {
        this.prometheus = prometheus;
    }

    public List<Series> queryRange(String promql, TimeWindow window, Duration step) {
        JsonNode body = call(() -> prometheus.get()
                .uri("/api/v1/query_range?query={q}&start={s}&end={e}&step={st}",
                        Map.of("q", promql,
                                "s", window.start().getEpochSecond(),
                                "e", window.end().getEpochSecond(),
                                "st", Math.max(1, step.toSeconds())))
                .retrieve()
                .body(JsonNode.class));

        List<Series> result = new ArrayList<>();
        for (JsonNode s : body.path("data").path("result")) {
            Map<String, String> labels = new TreeMap<>();
            s.path("metric").properties().forEach(f -> labels.put(f.getKey(), f.getValue().asString()));
            List<Sample> samples = new ArrayList<>();
            for (JsonNode v : s.path("values")) {
                samples.add(new Sample(Instant.ofEpochMilli(Math.round(v.path(0).asDouble() * 1000)),
                        parseValue(v.path(1).asString())));
            }
            result.add(new Series(labels, samples));
        }
        return result;
    }

    public List<String> metricNames() {
        JsonNode body = call(() -> prometheus.get().uri("/api/v1/label/__name__/values")
                .retrieve().body(JsonNode.class));
        List<String> names = new ArrayList<>();
        body.path("data").forEach(n -> names.add(n.asString()));
        return names;
    }

    private static double parseValue(String v) {
        return switch (v) {
            case "NaN" -> Double.NaN;
            case "+Inf" -> Double.POSITIVE_INFINITY;
            case "-Inf" -> Double.NEGATIVE_INFINITY;
            default -> Double.parseDouble(v);
        };
    }

    private static final tools.jackson.databind.json.JsonMapper JSON = tools.jackson.databind.json.JsonMapper.builder().build();

    private static JsonNode call(Supplier<JsonNode> request) {
        try {
            JsonNode body = request.get();
            if (body == null) {
                throw new BackendQueryException("Prometheus returned an empty response");
            }
            return body;
        } catch (RestClientResponseException e) {
            String detail = e.getResponseBodyAsString().strip();
            try {
                JsonNode err = JSON.readTree(detail);
                if (err.hasNonNull("error")) {
                    detail = err.path("error").asString();
                }
            } catch (Exception ignored) {
                // not JSON; keep the raw body
            }
            throw new BackendQueryException("Prometheus rejected the query (HTTP "
                    + e.getStatusCode().value() + "): " + detail, e);
        } catch (ResourceAccessException e) {
            throw new BackendQueryException("Prometheus is unreachable or timed out: " + e.getMessage(), e);
        }
    }

    public record Sample(Instant time, double value) {
    }

    /** One time series; labels are sorted by name. */
    public record Series(Map<String, String> labels, List<Sample> samples) {

        public String label(String name) {
            return labels.getOrDefault(name, "");
        }

        /** The sample closest to {@code t}, or NaN if none lies within {@code tolerance}. */
        public double valueAt(Instant t, Duration tolerance) {
            double best = Double.NaN;
            long bestDistance = Long.MAX_VALUE;
            for (Sample s : samples) {
                long d = Math.abs(Duration.between(s.time(), t).toMillis());
                if (d < bestDistance) {
                    bestDistance = d;
                    best = s.value();
                }
            }
            return bestDistance <= tolerance.toMillis() ? best : Double.NaN;
        }

        public Map<String, String> labelsWithout(List<String> names) {
            Map<String, String> copy = new LinkedHashMap<>(labels);
            names.forEach(copy::remove);
            return copy;
        }
    }
}
