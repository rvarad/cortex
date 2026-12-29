package com.cortex.cortex_rag_orchestration.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.web.client.RestClient;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.observation.ObservationRegistry;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;

/**
 * What Prometheus reads from rag before the first model call. Two things can go wrong here without
 * any error:
 *
 * <ul>
 *   <li>{@code increase()} doesn't see the first count of a counter born above zero, so the first
 *       calls after every deploy would be missing from the day's spend.
 *   <li>Prometheus's registry drops a second meter with the same name and other tag keys, so vision
 *       or chat would be missing altogether. Only the real registry shows that; a simple one keeps
 *       both.
 * </ul>
 *
 * <p>The lines are written out in full because {@code prometheus/rules/prices.yml} selects them by
 * these names and labels.
 */
class ModelCallMetricsAtStartupTest {

  private final ApplicationContextRunner rag = new ApplicationContextRunner()
      .withPropertyValues(
          "spring.ai.google.genai.chat.options.model=gemini-2.5-flash",
          "spring.ai.openai.audio.transcription.options.model=whisper-large-v3")
      .withBean(PrometheusMeterRegistry.class, () -> new PrometheusMeterRegistry(PrometheusConfig.DEFAULT))
      .withBean(ObservationRegistry.class, () -> ObservationRegistry.create())
      .withBean(ObjectMapper.class, () -> new ObjectMapper())
      .withBean(RestClient.class, () -> RestClient.create())
      .withBean(GcsStorageService.class, () -> mock(GcsStorageService.class))
      .withBean(GeminiTokens.class)
      .withBean(TranscriptionService.class);

  @Test
  void beforeAnyCall_everySeriesIsThereAtZero_soTheFirstCallIsSeenAsAnIncrease() {
    rag.run(context -> {
      assertThat(context).hasNotFailed();

      String scrape = context.getBean(PrometheusMeterRegistry.class).scrape();

      assertThat(scrape.lines()).contains(
          "rag_gemini_tokens_total{call=\"vision\",model=\"gemini-2.5-flash\",type=\"input\"} 0.0",
          "rag_gemini_tokens_total{call=\"vision\",model=\"gemini-2.5-flash\",type=\"input_audio\"} 0.0",
          "rag_gemini_tokens_total{call=\"vision\",model=\"gemini-2.5-flash\",type=\"cached\"} 0.0",
          "rag_gemini_tokens_total{call=\"vision\",model=\"gemini-2.5-flash\",type=\"output\"} 0.0",
          "rag_gemini_tokens_total{call=\"chat\",model=\"gemini-2.5-flash\",type=\"input\"} 0.0",
          "rag_gemini_tokens_total{call=\"chat\",model=\"gemini-2.5-flash\",type=\"cached\"} 0.0",
          "rag_gemini_tokens_total{call=\"chat\",model=\"gemini-2.5-flash\",type=\"output\"} 0.0",
          "rag_transcription_audio_seconds_total{model=\"whisper-large-v3\"} 0.0");
    });
  }
}
