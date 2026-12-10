package com.incidentlab.agent.tools;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import com.incidentlab.agent.observability.TimeWindow;
import java.time.Instant;
import java.util.Optional;

/** Typed access to a tool call's JSON input, with the incident window as the time default. */
public final class ToolInput {

    private final JsonNode node;
    private final TimeWindow incident;

    public ToolInput(JsonNode node, TimeWindow incident) {
        this.node = node == null ? JsonNodeFactory.instance.objectNode() : node;
        this.incident = incident;
    }

    public TimeWindow incident() {
        return incident;
    }

    public Optional<String> text(String field) {
        JsonNode v = node.get(field);
        if (v == null || v.isNull()) {
            return Optional.empty();
        }
        String s = v.asString().trim();
        return s.isEmpty() ? Optional.empty() : Optional.of(s);
    }

    public String requiredText(String field) {
        return text(field).orElseThrow(() -> new IllegalArgumentException("'" + field + "' is required"));
    }

    public int integer(String field, int defaultValue, int min, int max) {
        JsonNode v = node.get(field);
        if (v == null || v.isNull()) {
            return defaultValue;
        }
        if (!v.canConvertToInt()) {
            throw new IllegalArgumentException("'" + field + "' must be an integer");
        }
        return Math.max(min, Math.min(max, v.asInt()));
    }

    public boolean bool(String field, boolean defaultValue) {
        JsonNode v = node.get(field);
        return v == null || v.isNull() ? defaultValue : v.asBoolean(defaultValue);
    }

    /** {@code start}/{@code end} from the input, each defaulting to the incident window. */
    public TimeWindow window() {
        return window(incident.start());
    }

    /** Like {@link #window()} but with a different default start (e.g. earlier, to catch causes). */
    public TimeWindow window(Instant defaultStart) {
        Instant start = text("start").map(TimeWindow::parseInstant).orElse(defaultStart);
        Instant end = text("end").map(TimeWindow::parseInstant).orElse(incident.end());
        return new TimeWindow(start, end);
    }
}
