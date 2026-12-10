package com.incidentlab.agent.tools;

import com.incidentlab.agent.observability.PrometheusClient;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.stereotype.Component;

@Component
public class ListMetricNamesTool implements AgentTool {

    static final int MAX_NAMES = 150;

    private final PrometheusClient prometheus;

    public ListMetricNamesTool(PrometheusClient prometheus) {
        this.prometheus = prometheus;
    }

    @Override
    public String name() {
        return "list_metric_names";
    }

    @Override
    public String description() {
        return "Lists Prometheus metric names, optionally filtered by a substring (e.g. 'kafka', 'db_client', "
                + "'jvm_gc', 'hikari'). Call it before query_metrics when you are unsure what a metric is called.";
    }

    @Override
    public Map<String, Object> inputProperties() {
        return Schemas.props("contains", Schemas.string("Case-insensitive substring to filter names by."));
    }

    @Override
    public String execute(ToolInput input) {
        String filter = input.text("contains").map(s -> s.toLowerCase(Locale.ROOT)).orElse("");
        List<String> names = prometheus.metricNames().stream()
                .filter(n -> n.toLowerCase(Locale.ROOT).contains(filter))
                .filter(n -> !n.startsWith("traces_") || filter.startsWith("traces"))
                .sorted()
                .toList();
        if (names.isEmpty()) {
            return "No metric names contain '" + filter + "'.";
        }
        String shown = String.join("\n", names.subList(0, Math.min(MAX_NAMES, names.size())));
        return names.size() + " metric names" + (filter.isEmpty() ? "" : " containing '" + filter + "'")
                + (names.size() > MAX_NAMES ? " (first " + MAX_NAMES + " shown; filter to narrow)" : "")
                + ":\n" + shown;
    }
}
