package com.incidentlab.agent.agent;

import java.time.Instant;
import java.util.List;
import tools.jackson.databind.JsonNode;

/** Everything about one diagnosis run, written to {@code runs/} as JSON for audit and evaluation. */
public record RunLog(
        String label,
        String symptom,
        Instant windowStart,
        Instant windowEnd,
        String provider,
        String model,
        String effort,
        Instant startedAt,
        long durationMs,
        Status status,
        String error,
        JsonNode diagnosis,
        Usage usage,
        List<Turn> turns) {

    public enum Status { DIAGNOSED, NO_DIAGNOSIS, REFUSED, FAILED }

    public record Usage(int requests, int toolCalls, long inputTokens, long outputTokens,
                        long cacheWriteTokens, long cacheReadTokens, double estimatedCostUsd) {
    }

    public record Turn(
            int turn,
            String model,
            String finishReason,
            long latencyMs,
            long inputTokens,
            long outputTokens,
            long cacheWriteTokens,
            long cacheReadTokens,
            List<String> thinking,
            String text,
            List<ToolCall> toolCalls) {
    }

    public record ToolCall(String id, String name, JsonNode input, boolean error, long durationMs, String result) {
    }
}
