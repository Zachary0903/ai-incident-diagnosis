package com.incidentlab.agent.config;

import java.time.Duration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

/**
 * HTTP clients for the observability backends. The model client is not defined here: Spring AI
 * auto-configures one {@code ChatModel} for the provider named by {@code spring.ai.model.chat}.
 */
@Configuration
@EnableConfigurationProperties({AgentProperties.class, ObservabilityProperties.class})
public class AgentConfiguration {

    @Bean
    RestClient lokiRestClient(ObservabilityProperties props) {
        return restClient(props.lokiUrl());
    }

    @Bean
    RestClient tempoRestClient(ObservabilityProperties props) {
        return restClient(props.tempoUrl());
    }

    @Bean
    RestClient prometheusRestClient(ObservabilityProperties props) {
        return restClient(props.prometheusUrl());
    }

    private static RestClient restClient(String baseUrl) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(5));
        factory.setReadTimeout(Duration.ofSeconds(30));
        return RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
    }
}
