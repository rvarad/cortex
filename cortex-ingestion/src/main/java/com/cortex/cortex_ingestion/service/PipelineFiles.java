package com.cortex.cortex_ingestion.service;

import org.springframework.stereotype.Component;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * Counts how files end: {@code pipeline.files{outcome}}. A failed file counts when the sweep has
 * cleaned it, about 50 minutes after it failed: the one place every failed file passes. One deleted
 * before that never counts. Rejected files don't count: the pipeline did its job.
 */
@Component
public class PipelineFiles {

  private final Counter completed;
  private final Counter failed;

  // Created at zero: Prometheus's increase() misses the first count of a counter born above zero.
  public PipelineFiles(MeterRegistry meterRegistry) {
    this.completed = counter(meterRegistry, "completed");
    this.failed = counter(meterRegistry, "failed");
  }

  /** Call after the commit: a transaction that rolls back completed nothing. */
  public void completed() {
    completed.increment();
  }

  /** Call after the commit, as for {@link #completed()}. */
  public void failed() {
    failed.increment();
  }

  private static Counter counter(MeterRegistry meterRegistry, String outcome) {
    return Counter.builder("pipeline.files")
        .description("Files whose run ended, by outcome")
        .tag("outcome", outcome)
        .register(meterRegistry);
  }
}
