package com.devrelay.engine.config;

import io.netty.channel.ChannelOption;
import java.time.Duration;
import java.util.List;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.reactive.CorsWebFilter;
import org.springframework.web.cors.reactive.UrlBasedCorsConfigurationSource;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;

@Configuration
public class WebConfig {

    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE)
    public CorsWebFilter corsWebFilter(DevRelayProperties props) {
        CorsConfiguration cors = new CorsConfiguration();
        cors.setAllowedOrigins(props.corsOrigins());
        cors.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE", "OPTIONS"));
        cors.setAllowedHeaders(List.of("*"));
        cors.setExposedHeaders(List.of("Location"));
        cors.setMaxAge(3600L);
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", cors);
        return new CorsWebFilter(source);
    }

    @Bean
    public ConnectionProvider outboundConnectionProvider(DevRelayProperties props) {
        DevRelayProperties.Http http = props.http();
        return ConnectionProvider.builder("devrelay-outbound")
                .maxConnections(http.maxConnections())
                .pendingAcquireMaxCount(http.pendingAcquireMax())
                .pendingAcquireTimeout(Duration.ofMillis(http.pendingAcquireTimeoutMs()))
                .maxIdleTime(Duration.ofSeconds(20))
                .evictInBackground(Duration.ofSeconds(30))
                .build();
    }

    @Bean
    public WebClient outboundWebClient(DevRelayProperties props, ConnectionProvider outboundConnectionProvider) {
        HttpClient httpClient = HttpClient.create(outboundConnectionProvider)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, props.http().connectTimeoutMs());
        return WebClient.builder()
                .clientConnector(new ReactorClientHttpConnector(httpClient))
                .codecs(codecs -> codecs.defaultCodecs().maxInMemorySize(props.http().maxResponseBytes()))
                .build();
    }
}
