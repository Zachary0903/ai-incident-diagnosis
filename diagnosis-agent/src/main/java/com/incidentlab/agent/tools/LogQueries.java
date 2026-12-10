package com.incidentlab.agent.tools;

import java.util.Locale;

/** LogQL building blocks shared by the log tools. */
final class LogQueries {

    /** Logger the services use to record deploys, migrations and config/feature-flag changes. */
    static final String CHANGE_LOGGER = "deployments";

    private LogQueries() {
    }

    static String selector(String service) {
        return service == null ? "{service_name=~\".+\"}" : "{service_name=\"" + escape(service) + "\"}";
    }

    /** A {@code detected_level} filter for this level and everything more severe. */
    static String minLevel(String level) {
        return switch (level.toLowerCase(Locale.ROOT)) {
            case "error" -> " | detected_level=~\"error|fatal|critical\"";
            case "warn", "warning" -> " | detected_level=~\"warn|warning|error|fatal|critical\"";
            case "info" -> " | detected_level=~\"info|warn|warning|error|fatal|critical\"";
            case "debug", "all" -> "";
            default -> throw new IllegalArgumentException("min_level must be one of error, warn, info, debug");
        };
    }

    static String escape(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    /** Separates the original log line from the fields appended by {@link #contains}. */
    static final String MARKER = "␞";

    /**
     * Case-insensitive literal match on the log line <em>or</em> the logger and exception fields.
     * Those fields are structured metadata, so they are appended to the line with
     * {@code line_format} (after {@link #MARKER}) before the line filter runs; use
     * {@link #originalLine} to recover the line.
     */
    static String contains(String text) {
        String literal = text.replace("`", "").replace("\\E", "");
        return " | line_format \"{{__line__}}" + MARKER + "{{.scope_name}} {{.exception_type}} {{.exception_message}}\""
                + " |~ `(?i)\\Q" + literal + "\\E`";
    }

    static String originalLine(String line) {
        int i = line.indexOf(MARKER);
        return i < 0 ? line : line.substring(0, i);
    }
}
