package com.incidentlab.agent.tools;

import com.incidentlab.agent.observability.LokiClient;
import com.incidentlab.agent.observability.LokiClient.LogEntry;
import com.incidentlab.agent.observability.TimeWindow;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/** Deploys, migrations and config/feature-flag changes, as recorded by the services themselves. */
@Component
public class RecentChangesTool implements AgentTool {

    static final Duration LOOKBACK = Duration.ofHours(3);

    private final LokiClient loki;

    public RecentChangesTool(LokiClient loki) {
        this.loki = loki;
    }

    @Override
    public String name() {
        return "list_recent_changes";
    }

    @Override
    public String description() {
        return "Lists change events (deployments, database migrations, configuration and feature-flag changes) "
                + "recorded by the services, oldest first. By default covers the 3 hours before the incident "
                + "window through its end. A change shortly before the onset is a strong lead, but confirm the "
                + "mechanism with logs, traces or metrics; some incidents have no related change.";
    }

    @Override
    public Map<String, Object> inputProperties() {
        return Schemas.props(
                "start", Schemas.string("Start of the time range, ISO-8601 UTC. Defaults to 3 hours before the incident window."),
                "end", Schemas.string(Schemas.END_DESC));
    }

    @Override
    public String execute(ToolInput input) {
        TimeWindow w = input.window(input.incident().start().minus(LOOKBACK));
        // trace ids are deliberately not kept: change events are logged inside lab admin requests
        String logql = "{service_name=~\".+\"} | scope_name=\"" + LogQueries.CHANGE_LOGGER + "\" | keep service_name";
        List<LogEntry> changes = new ArrayList<>(loki.query(logql, w, 200));
        Collections.reverse(changes);
        StringBuilder out = new StringBuilder();
        out.append(changes.size()).append(" change events between ").append(Format.time(w.start()))
                .append(" and ").append(Format.time(w.end())).append(changes.isEmpty() ? ".\n" : ":\n");
        for (LogEntry e : changes) {
            out.append("- ").append(Format.time(e.timestamp())).append("  ").append(e.service())
                    .append(": ").append(Format.truncate(e.line(), 400)).append("\n");
        }
        return out.toString();
    }
}
