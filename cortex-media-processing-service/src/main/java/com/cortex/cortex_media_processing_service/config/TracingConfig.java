package com.cortex.cortex_media_processing_service.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.server.observation.ServerRequestObservationContext;

import io.micrometer.observation.ObservationPredicate;

@Configuration
public class TracingConfig {

  // Every Prometheus scrape would otherwise be a trace, and bury the uploads in Tempo.
  @Bean
  ObservationPredicate noActuatorObservations() {
    return (name, context) -> !(context instanceof ServerRequestObservationContext request
        && request.getCarrier().getRequestURI().startsWith("/actuator"));
  }
}
