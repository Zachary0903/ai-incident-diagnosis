package com.incidentlab.agent.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** Base URLs of the Loki, Tempo and Prometheus HTTP APIs ({@code observability.*}). */
@ConfigurationProperties("observability")
public record ObservabilityProperties(String lokiUrl, String tempoUrl, String prometheusUrl) {
}
