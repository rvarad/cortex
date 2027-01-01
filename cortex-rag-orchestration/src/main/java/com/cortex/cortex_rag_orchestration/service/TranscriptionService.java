package com.cortex.cortex_rag_orchestration.service;

import java.io.InputStream;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.MediaType;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import com.google.common.util.concurrent.RateLimiter;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
@RequiredArgsConstructor
public class TranscriptionService {

  private final RestClient audioRestClient;
  private final ObjectMapper objectMapper;

  @Value("${spring.ai.openai.audio.transcription.options.model}")
  private String model;

  private final GcsStorageService gcsStorageService;

  private final ObservationRegistry observationRegistry;

  private final MeterRegistry meterRegistry;

  private static final double NO_SPEECH_THRESHOLD = 0.6;

  private final RateLimiter transcriptionRateLimiter = RateLimiter.create(20.0 / 60.0);

  private static final Map<String, String> languageCodeMap = Arrays.stream(Locale.getISOLanguages())
      .collect(Collectors.toMap(
          code -> Locale.of(code).getDisplayLanguage(Locale.ENGLISH).toLowerCase(),
          code -> code,
          (existing, duplicate) -> existing));

  public record TranscriptionResult(String transcript, String languageCode) {
  }

  // Created at zero: Prometheus's increase() misses the first count of a counter born above zero.
  @PostConstruct
  void createCounter() {
    audioSeconds();
  }

  private Counter audioSeconds() {
    return Counter.builder("rag.transcription.audio")
        .description("Audio transcribed")
        .baseUnit("seconds")
        .tag("model", model)
        .register(meterRegistry);
  }

  public TranscriptionResult transcribe(String objectName) {
    try {
      transcriptionRateLimiter.acquire();

      int maxRetries = 3;
      int retryDelayMs = 1000;

      for (int attempt = 1; attempt <= maxRetries; attempt++) {
        try (InputStream audioStream = gcsStorageService.getFileStream(objectName)) {
          log.info("Transcribing file: {}, attempt: {}/{}", objectName, attempt, maxRetries);

          String filename = objectName.substring(objectName.lastIndexOf("/") + 1);

          InputStreamResource resource = new InputStreamResource(audioStream) {
            @Override
            public String getFilename() {
              return filename;
            }

            @Override
            public long contentLength() {
              return gcsStorageService.getFileSize(objectName);
            }
          };

          MultipartBodyBuilder builder = new MultipartBodyBuilder();
          builder.part("file", resource, MediaType.parseMediaType("audio/wav"));
          builder.part("model", model);
          builder.part("response_format", "verbose_json");

          // Observed by hand, around the HTTP client's own span: that one can't carry the audio's length.
          Observation observation = Observation.createNotStarted("rag.transcription", observationRegistry)
              .lowCardinalityKeyValue("model", model);

          JsonNode rootNode = observation.observeChecked(() -> {
            String jsonOutput = audioRestClient.post()
                .uri("/v1/audio/transcriptions")
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(builder.build())
                .retrieve()
                .body(String.class);

            JsonNode reply = objectMapper.readTree(jsonOutput);
            double seconds = reply.path("duration").asDouble();
            audioSeconds().increment(seconds);
            observation.highCardinalityKeyValue("audio.seconds", String.valueOf(seconds));
            return reply;
          });

          StringBuilder sb = new StringBuilder();
          for (JsonNode segment : rootNode.path("segments")) {
            if (segment.path("no_speech_prob").asDouble(0.0) > NO_SPEECH_THRESHOLD)
              continue;
            sb.append(segment.path("text").asText());
          }
          String text = sb.toString().strip();
          String language = toIsoCode(rootNode.path("language").asText());

          log.info("Transcription completed for: {}", objectName);

          return new TranscriptionResult(text, language);

        } catch (Exception e) { // Retried: the pipeline's only retry, kept until the retry ADR decides.
          log.warn("Transcription attempt {}/{} failed for {}, Error: {}", attempt, maxRetries, objectName,
              e.getMessage());

          if (attempt == maxRetries)
            throw e;

          Thread.sleep(attempt * retryDelayMs);
        }
      }

      throw new RuntimeException("Transcription retries exhausted for: " + objectName);

    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while transcribing " + objectName, e);
    } catch (Exception e) {
      // Wrapped, not logged: this runs inside a Supplier, which can't throw a checked exception.
      throw new RuntimeException("Failed to transcribe file: " + objectName, e);
    }
  }

  private String toIsoCode(String language) {
    if (language == null || language.isBlank())
      return "en";

    return languageCodeMap.getOrDefault(language, "en");
  }
}
