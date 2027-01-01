package com.cortex.cortex_rag_orchestration.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import com.google.auth.oauth2.AccessToken;
import com.google.auth.oauth2.GoogleCredentials;
import com.google.genai.Client;
import com.google.genai.errors.ClientException;
import com.google.genai.types.HttpOptions;
import com.sun.net.httpserver.HttpServer;

import io.micrometer.common.KeyValue;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;

/**
 * A vision call reports the tokens Gemini bills for, split by price: on a counter, for the day's
 * spend, and on the call's span, for the cost of one file. Counting never decides whether a chunk
 * succeeds: a reply without numbers still gives its summary.
 *
 * <p>The Gemini client is the real one, pointed at a local HTTP server that answers with Gemini's
 * JSON. Its {@code models} is a final field, so a mock can't stand in for it.
 */
class VisionServiceTokensTest {

  private static final String MODEL = "gemini-2.5-flash";

  private static final String FILE_ID = "3f1c9a52-7d0e-4b6a-9c55-0a1b2c3d4e5f";

  private static final String VIDEO_PATH = "chunks/" + FILE_ID + "/video_chunk_000.mp4";

  private static final String SUMMARY = "A desk with an open laptop.";

  /** A 60-second chunk with sound. */
  private static final String VIDEO_SOUND_AND_TEXT = """
      [{"modality": "VIDEO", "tokenCount": 15480},
       {"modality": "AUDIO", "tokenCount": 1920},
       {"modality": "TEXT", "tokenCount": 300}]""";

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

  private HttpServer gemini;

  private volatile int status = 200;

  private volatile String reply;

  private VisionService visionService;

  @BeforeEach
  void setUp() throws IOException {
    gemini = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    gemini.createContext("/", exchange -> {
      exchange.getRequestBody().readAllBytes();
      byte[] body = reply.getBytes(StandardCharsets.UTF_8);
      exchange.getResponseHeaders().add("Content-Type", "application/json");
      exchange.sendResponseHeaders(status, body.length);
      try (OutputStream out = exchange.getResponseBody()) {
        out.write(body);
      }
    });
    gemini.start();

    Client client = Client.builder()
        .vertexAI(true)
        .project("test-project")
        .location("us-central1")
        .credentials(GoogleCredentials.create(
            new AccessToken("test-token", Date.from(Instant.now().plus(Duration.ofDays(1))))))
        .httpOptions(HttpOptions.builder().baseUrl("http://127.0.0.1:" + gemini.getAddress().getPort()).build())
        .build();

    visionService = new VisionService(client, mock(GcsStorageService.class), observationRegistry,
        new GeminiTokens(meterRegistry, MODEL));
    ReflectionTestUtils.setField(visionService, "bucketName", "cortex-dev-bucket");
  }

  @AfterEach
  void tearDown() {
    gemini.stop(0);
  }

  @Test
  void aChunkWithSound_countsItsAudioApart_andItsThinkingAsOutput() {
    // Audio costs more than video or text; thinking costs what the answer costs.
    geminiAnswers("""
        {"promptTokenCount": 17700, "candidatesTokenCount": 200, "thoughtsTokenCount": 800,
         "totalTokenCount": 18700, "promptTokensDetails": %s}""".formatted(VIDEO_SOUND_AND_TEXT));

    String summary = visionService.generateDescription(VIDEO_PATH);

    assertThat(summary).isEqualTo(SUMMARY);
    assertTokens(15_780, 1_920, 0, 1_000);
  }

  @Test
  void noThinking_countsTheAnswerAlone_asOutput() {
    geminiAnswers("""
        {"promptTokenCount": 17700, "candidatesTokenCount": 200, "totalTokenCount": 17900,
         "promptTokensDetails": %s}""".formatted(VIDEO_SOUND_AND_TEXT));

    visionService.generateDescription(VIDEO_PATH);

    assertTokens(15_780, 1_920, 0, 200);
  }

  @Test
  void aBlockedAnswer_failsTheChunk_butItsTokensAreCounted_becauseTheyAreBilled() {
    reply = """
        {"candidates": [{"finishReason": "SAFETY"}], "modelVersion": "gemini-2.5-flash",
         "usageMetadata": {"promptTokenCount": 17700, "thoughtsTokenCount": 800, "totalTokenCount": 18500,
                           "promptTokensDetails": %s}}""".formatted(VIDEO_SOUND_AND_TEXT);

    assertThatThrownBy(() -> visionService.generateDescription(VIDEO_PATH))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("SAFETY");

    assertTokens(15_780, 1_920, 0, 800);
  }

  @Test
  void aSilentChunk_countsNoAudio() {
    geminiAnswers("""
        {"promptTokenCount": 15780, "candidatesTokenCount": 200, "totalTokenCount": 15980,
         "promptTokensDetails": [{"modality": "VIDEO", "tokenCount": 15480},
                                 {"modality": "TEXT", "tokenCount": 300}]}""");

    visionService.generateDescription(VIDEO_PATH);

    assertTokens(15_780, 0, 0, 200);
  }

  @Test
  void noModalityDetails_countsTheWholePromptAsInput_soNoTokenIsLost() {
    geminiAnswers("""
        {"promptTokenCount": 17700, "candidatesTokenCount": 200, "totalTokenCount": 17900}""");

    visionService.generateDescription(VIDEO_PATH);

    assertTokens(17_700, 0, 0, 200);
  }

  @Test
  void modalityDetailsShortOfTheTotal_countTheRestAsInput_soNoTokenIsLost() {
    // The video's own line is missing: 15,480 of the 17,700 tokens are named nowhere.
    geminiAnswers("""
        {"promptTokenCount": 17700, "candidatesTokenCount": 200, "totalTokenCount": 17900,
         "promptTokensDetails": [{"modality": "AUDIO", "tokenCount": 1920},
                                 {"modality": "TEXT", "tokenCount": 300}]}""");

    visionService.generateDescription(VIDEO_PATH);

    assertTokens(15_780, 1_920, 0, 200);
  }

  @Test
  void noUsageMetadata_keepsTheSummary_andCountsNothing() {
    // A lost number must not fail the chunk: that would fail the file.
    geminiAnswers(null);

    String summary = visionService.generateDescription(VIDEO_PATH);

    assertThat(summary).isEqualTo(SUMMARY);
    assertTokens(0, 0, 0, 0);
  }

  @Test
  void aFailedCall_propagatesAsItIs_andCountsNothing() {
    // 400: the client doesn't retry it, as it might a 429 or a 5xx.
    status = 400;
    reply = """
        {"error": {"code": 400, "message": "Unsupported video", "status": "INVALID_ARGUMENT"}}""";

    assertThatThrownBy(() -> visionService.generateDescription(VIDEO_PATH))
        .isInstanceOf(ClientException.class)
        .hasMessageContaining("Unsupported video");

    assertTokens(0, 0, 0, 0);
  }

  @Test
  void theSpan_carriesTheSameNumbersAsTheCounter_soOneFilesCostCanBeReadOffItsTrace() {
    // Four different numbers, none zero, so a mix-up between two of them shows.
    geminiAnswers("""
        {"promptTokenCount": 17700, "candidatesTokenCount": 200, "thoughtsTokenCount": 800,
         "totalTokenCount": 18700, "cachedContentTokenCount": 300, "promptTokensDetails": %s,
         "cacheTokensDetails": [{"modality": "TEXT", "tokenCount": 300}]}""".formatted(VIDEO_SOUND_AND_TEXT));

    visionService.generateDescription(VIDEO_PATH);

    assertTokens(15_480, 1_920, 300, 1_000);
    assertThat(spans).as("one span for the call").hasSize(1);
    for (String type : List.of("input", "input_audio", "cached", "output")) {
      KeyValue onSpan = spans.get(0).getHighCardinalityKeyValue("tokens." + type);
      assertThat(onSpan).as("tokens.%s on the span", type).isNotNull();
      assertThat(Double.parseDouble(onSpan.getValue())).as("tokens.%s on the span", type).isEqualTo(counted(type));
    }
  }

  @Test
  void theFilesId_isNeverAMetricTag_becauseEachValueIsANewTimeSeries() {
    geminiAnswers("""
        {"promptTokenCount": 17700, "candidatesTokenCount": 200, "totalTokenCount": 17900}""");

    visionService.generateDescription(VIDEO_PATH);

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

  /** @param usage the usageMetadata object, or null for a reply without one */
  private void geminiAnswers(String usage) {
    reply = """
        {"candidates": [{"content": {"role": "model", "parts": [{"text": "%s"}]}, "finishReason": "STOP"}],
         "modelVersion": "gemini-2.5-flash"%s}""".formatted(SUMMARY, usage == null ? "" : ", \"usageMetadata\": " + usage);
  }

  private void assertTokens(double input, double inputAudio, double cached, double output) {
    assertThat(counted("input")).as("input").isEqualTo(input);
    assertThat(counted("input_audio")).as("input_audio").isEqualTo(inputAudio);
    assertThat(counted("cached")).as("cached").isEqualTo(cached);
    assertThat(counted("output")).as("output").isEqualTo(output);
  }

  private double counted(String type) {
    return meterRegistry.find("rag.gemini.tokens").tags("model", MODEL, "call", "vision", "type", type).counters()
        .stream().mapToDouble(Counter::count).sum();
  }
}
