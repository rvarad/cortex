package com.cortex.cortex_rag_orchestration.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.ExpectedCount.once;
import static org.springframework.test.web.client.ExpectedCount.times;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.io.ByteArrayInputStream;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

import com.cortex.cortex_rag_orchestration.service.TranscriptionService.TranscriptionResult;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.common.KeyValue;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;

/**
 * A transcription reports the seconds of audio Groq was given: on a counter, and on the call's
 * span. Its price is 0 on the free tier; the seconds are what a paid tier would bill. Counting
 * never decides whether a chunk succeeds.
 */
class TranscriptionServiceAudioSecondsTest {

  private static final String MODEL = "whisper-large-v3";

  private static final String FILE_ID = "3f1c9a52-7d0e-4b6a-9c55-0a1b2c3d4e5f";

  private static final String AUDIO_PATH = "chunks/" + FILE_ID + "/audio_chunk_000.wav";

  private static final String GROQ_URL = "https://groq.test/v1/audio/transcriptions";

  private static final String SPOKEN = """
      {"language": "english", "duration": 61.44, "text": " Hello there.",
       "segments": [{"text": " Hello there.", "no_speech_prob": 0.01}]}""";

  private final MeterRegistry meterRegistry = new SimpleMeterRegistry();

  private final List<Observation.Context> spans = new CopyOnWriteArrayList<>();

  private final ObservationRegistry observationRegistry = ObservationRegistry.create();

  {
    observationRegistry.observationConfig().observationHandler(new ObservationHandler<>() {
      @Override
      public boolean supportsContext(Observation.Context context) {
        return true;
      }

      @Override
      public void onStop(Observation.Context context) {
        spans.add(context);
      }
    });
  }

  private final RestClient.Builder groqClient = RestClient.builder().baseUrl("https://groq.test");

  /** Bound before the client is built: it swaps the builder's request factory for its own. */
  private final MockRestServiceServer groq = MockRestServiceServer.bindTo(groqClient).build();

  private final GcsStorageService gcsStorageService = mock(GcsStorageService.class);

  private final TranscriptionService transcriptionService = new TranscriptionService(groqClient.build(),
      new ObjectMapper(), gcsStorageService, observationRegistry, meterRegistry);

  @BeforeEach
  void setUp() {
    ReflectionTestUtils.setField(transcriptionService, "model", MODEL);
    // A new stream each time: every attempt reads the audio again.
    when(gcsStorageService.getFileStream(anyString())).thenAnswer(call -> new ByteArrayInputStream(new byte[4]));
    when(gcsStorageService.getFileSize(anyString())).thenReturn(4L);
  }

  @Test
  void theAudiosLength_isCountedToTheFraction_andTheSpanCarriesTheSameNumber() {
    groqAnswers(SPOKEN);

    transcriptionService.transcribe(AUDIO_PATH);

    assertThat(countedSeconds()).isEqualTo(61.44);
    assertThat(spans).as("one span for the call").hasSize(1);
    KeyValue onSpan = spans.get(0).getHighCardinalityKeyValue("audio.seconds");
    assertThat(onSpan).as("audio.seconds on the span").isNotNull();
    assertThat(Double.parseDouble(onSpan.getValue())).as("audio.seconds on the span").isEqualTo(61.44);
  }

  @Test
  void noDuration_keepsTheTranscript_andCountsNothing() {
    // A lost number must not fail the chunk: that would fail the file.
    groqAnswers("""
        {"language": "english", "text": " Hello there.",
         "segments": [{"text": " Hello there.", "no_speech_prob": 0.01}]}""");

    TranscriptionResult result = transcriptionService.transcribe(AUDIO_PATH);

    assertThat(result.transcript()).isEqualTo("Hello there.");
    assertThat(countedSeconds()).isZero();
  }

  @Test
  void aSilentChunk_isStillCounted_becauseGroqListenedToIt() {
    groqAnswers("""
        {"language": "english", "duration": 60.0, "text": "", "segments": []}""");

    TranscriptionResult result = transcriptionService.transcribe(AUDIO_PATH);

    assertThat(result.transcript()).isEmpty();
    assertThat(countedSeconds()).isEqualTo(60.0);
  }

  @Test
  void aCallGroqRefuses_propagates_andCountsNothing() {
    groq.expect(times(3), requestTo(GROQ_URL)).andRespond(withStatus(HttpStatus.UNAUTHORIZED));

    assertThatThrownBy(() -> transcriptionService.transcribe(AUDIO_PATH))
        .hasRootCauseInstanceOf(HttpClientErrorException.Unauthorized.class);

    assertThat(countedSeconds()).isZero();
  }

  @Test
  void aRetryThatSucceeds_isCountedOnce_notOncePerAttempt() {
    groq.expect(once(), requestTo(GROQ_URL)).andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));
    groqAnswers(SPOKEN);

    transcriptionService.transcribe(AUDIO_PATH);

    assertThat(countedSeconds()).isEqualTo(61.44);
  }

  @Test
  void theFilesId_isNeverAMetricTag_becauseEachValueIsANewTimeSeries() {
    groqAnswers(SPOKEN);

    transcriptionService.transcribe(AUDIO_PATH);

    assertThat(meterRegistry.getMeters()).flatExtracting(meter -> meter.getId().getTags())
        .isNotEmpty()
        .extracting(Tag::getValue)
        .noneMatch(value -> value.contains(FILE_ID));
    // A span's low-cardinality values become tags on the timer that Boot makes from it.
    assertThat(spans.get(0).getLowCardinalityKeyValues())
        .isNotEmpty()
        .extracting(KeyValue::getValue)
        .noneMatch(value -> value.contains(FILE_ID));
  }

  private void groqAnswers(String json) {
    groq.expect(once(), requestTo(GROQ_URL)).andRespond(withSuccess(json, MediaType.APPLICATION_JSON));
  }

  private double countedSeconds() {
    return meterRegistry.find("rag.transcription.audio").tags("model", MODEL).counters()
        .stream().mapToDouble(Counter::count).sum();
  }
}
