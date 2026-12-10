package com.incidentlab.agent.tools;

import com.incidentlab.agent.observability.PrometheusClient;
import com.incidentlab.agent.observability.PrometheusClient.Sample;
import com.incidentlab.agent.observability.PrometheusClient.Series;
import com.incidentlab.agent.observability.TimeWindow;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/** Arbitrary PromQL range query, summarised per series. */
@Component
public class QueryMetricsTool implements AgentTool {

    static final int MAX_SERIES = 20;
    static final int POINTS = 10;
    /** Labels that identify the exporter rather than the thing measured. */
    static final List<String> NOISE_LABELS = List.of("instance", "job", "service_instance_id", "service_version",
            "network_protocol_version", "url_scheme", "otel_scope_name", "otel_scope_version");

    private final PrometheusClient prometheus;

    public QueryMetricsTool(PrometheusClient prometheus) {
        this.prometheus = prometheus;
    }

    @Override
    public String name() {
        return "query_metrics";
    }

    @Override
    public String description() {
        return "Runs a PromQL range query and returns, per series (max 20), its labels, min/avg/max/last and 10 "
                + "samples across the time range. Use it for specifics the overview doesn't show: a single "
                + "endpoint's latency percentiles, connection pool waits and timeouts, JVM memory/GC/threads, Kafka "
                + "lag per partition. Counters need rate() or increase(). Aggregate with sum by (...) to stay under "
                + "20 series. Find metric names with list_metric_names.";
    }

    @Override
    public Map<String, Object> inputProperties() {
        return Schemas.props(
                "promql", Schemas.string("PromQL expression, e.g. "
                        + "histogram_quantile(0.99, sum by (le) (rate(http_server_request_duration_seconds_bucket{service_name=\"order-service\"}[1m])))"),
                "start", Schemas.string(Schemas.START_DESC),
                "end", Schemas.string(Schemas.END_DESC),
                "step_seconds", Schemas.integer("Resolution in seconds (min 15). Defaults to 1/60 of the time range."));
    }

    @Override
    public List<String> requiredInputs() {
        return List.of("promql");
    }

    @Override
    public String execute(ToolInput input) {
        String promql = input.requiredText("promql");
        TimeWindow w = input.window();
        long defaultStep = Math.max(15, w.length().toSeconds() / 60);
        Duration step = Duration.ofSeconds(input.integer("step_seconds", (int) defaultStep, 15, 86_400));

        List<Series> series = prometheus.queryRange(promql, w, step).stream()
                .filter(s -> !s.label("http_route").matches("/admin.*|/actuator.*"))
                .toList();
        StringBuilder out = new StringBuilder();
        out.append(series.size()).append(" series for ").append(promql).append("\n")
                .append("Time range ").append(Format.time(w.start())).append(" .. ").append(Format.time(w.end()))
                .append(", step ").append(step.toSeconds()).append("s\n");
        if (series.isEmpty()) {
            out.append("No data. Check the metric name and labels (list_metric_names) or widen the time range.\n");
            return out.toString();
        }
        if (series.size() > MAX_SERIES) {
            out.append("Showing the first ").append(MAX_SERIES)
                    .append("; aggregate with sum by (...) / topk(...) to see the rest.\n");
        }
        for (Series s : series.subList(0, Math.min(MAX_SERIES, series.size()))) {
            out.append("\n").append(Format.labels(s.labelsWithout(NOISE_LABELS))).append("\n");
            List<Sample> finite = s.samples().stream().filter(x -> Double.isFinite(x.value())).toList();
            if (finite.isEmpty()) {
                out.append("  no finite values\n");
                continue;
            }
            double min = finite.stream().mapToDouble(Sample::value).min().orElse(Double.NaN);
            double maxV = finite.stream().mapToDouble(Sample::value).max().orElse(Double.NaN);
            double avg = finite.stream().mapToDouble(Sample::value).average().orElse(Double.NaN);
            Sample last = finite.get(finite.size() - 1);
            out.append("  min ").append(Format.num(min)).append(", avg ").append(Format.num(avg))
                    .append(", max ").append(Format.num(maxV)).append(", last ").append(Format.num(last.value()))
                    .append(" at ").append(Format.hms(last.time())).append("\n  ");
            int n = s.samples().size();
            for (int i = 0; i < POINTS && n > 0; i++) {
                Sample x = s.samples().get(n == 1 ? 0 : (int) ((long) i * (n - 1) / (POINTS - 1)));
                out.append(Format.hms(x.time())).append("=").append(Format.num(x.value())).append(i < POINTS - 1 ? "  " : "");
                if (n == 1) {
                    break;
                }
            }
            out.append("\n");
        }
        return out.toString();
    }
}
