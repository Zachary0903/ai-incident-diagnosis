package com.incidentlab.agent.tools;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * JSON Schema fragments for tool inputs.
 *
 * <p>Everything is built from {@link LinkedHashMap}s so tool definitions serialize identically on
 * every run: tools are the first thing in the prompt, so any byte change would invalidate the
 * prompt cache for the whole request.
 */
public final class Schemas {

    public static final String START_DESC = "Start of the time range, ISO-8601 UTC (e.g. 2026-11-24T00:10:00Z). "
            + "Defaults to the start of the incident window.";
    public static final String END_DESC = "End of the time range, ISO-8601 UTC. Defaults to the end of the incident window.";

    private Schemas() {
    }

    /** An ordered property map from alternating name/schema arguments. */
    public static Map<String, Object> props(Object... nameSchemaPairs) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < nameSchemaPairs.length; i += 2) {
            m.put((String) nameSchemaPairs[i], nameSchemaPairs[i + 1]);
        }
        return m;
    }

    public static Map<String, Object> string(String description) {
        return schema("string", description);
    }

    public static Map<String, Object> integer(String description) {
        return schema("integer", description);
    }

    public static Map<String, Object> bool(String description) {
        return schema("boolean", description);
    }

    public static Map<String, Object> enumOf(String description, String... values) {
        Map<String, Object> m = schema("string", description);
        m.put("enum", List.copyOf(Arrays.asList(values)));
        return m;
    }

    public static Map<String, Object> arrayOf(String description, Map<String, Object> items) {
        Map<String, Object> m = schema("array", description);
        m.put("items", items);
        return m;
    }

    /** A strict nested object: every property required, no extra properties. */
    public static Map<String, Object> object(String description, Map<String, Object> properties) {
        Map<String, Object> m = schema("object", description);
        m.put("properties", properties);
        m.put("required", List.copyOf(properties.keySet()));
        m.put("additionalProperties", false);
        return m;
    }

    private static Map<String, Object> schema(String type, String description) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", type);
        m.put("description", description);
        return m;
    }
}
