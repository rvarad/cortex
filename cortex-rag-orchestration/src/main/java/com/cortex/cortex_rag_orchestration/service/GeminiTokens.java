package com.cortex.cortex_rag_orchestration.service;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.ai.chat.metadata.Usage;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.google.genai.types.GenerateContentResponseUsageMetadata;
import com.google.genai.types.MediaModality;
import com.google.genai.types.ModalityTokenCount;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * Counts the tokens Gemini bills for, split by price: {@code rag.gemini.tokens{model, call, type}}.
 * Dollars are worked out in {@code prometheus/rules/prices.yml}.
 *
 * <p>Chat is counted here too, although Spring AI has a token metric: that one leaves out cached
 * input, which costs a tenth of normal input.
 */
@Component
public class GeminiTokens {

  private static final String INPUT = "input";
  private static final String INPUT_AUDIO = "input_audio";
  private static final String CACHED = "cached";
  private static final String OUTPUT = "output";

  private static final String VISION = "vision";
  private static final String CHAT = "chat";

  private final MeterRegistry meterRegistry;
  private final String chatModel;

  public GeminiTokens(MeterRegistry meterRegistry,
      @Value("${spring.ai.google.genai.chat.options.model}") String chatModel) {
    this.meterRegistry = meterRegistry;
    this.chatModel = chatModel;

    // Created at zero: Prometheus's increase() misses the first count of a counter born above zero.
    for (String type : List.of(INPUT, INPUT_AUDIO, CACHED, OUTPUT)) {
      counter(VisionService.MODEL_NAME, VISION, type);
      counter(chatModel, CHAT, type);
    }
  }

  /** @return the counts by type, for the call's span; empty when Gemini reported no usage. */
  public Map<String, Integer> countVision(Optional<GenerateContentResponseUsageMetadata> usage) {
    return usage.map(reported -> count(VisionService.MODEL_NAME, VISION, reported)).orElse(Map.of());
  }

  /** One model round. Null when the round ended before Gemini reported any usage. */
  public void countChat(Usage usage) {
    // Gemini's own object: Spring AI's getters have no output count that includes thinking.
    if (usage != null && usage.getNativeUsage() instanceof GenerateContentResponseUsageMetadata reported) {
      count(chatModel, CHAT, reported);
    }
  }

  private Map<String, Integer> count(String model, String call, GenerateContentResponseUsageMetadata usage) {
    // promptTokenCount includes the cached tokens, and the cached tokens include cached audio.
    int cached = usage.cachedContentTokenCount().orElse(0);
    int inputAudio = audio(usage.promptTokensDetails()) - audio(usage.cacheTokensDetails());

    Map<String, Integer> tokens = Map.of(
        INPUT, usage.promptTokenCount().orElse(0) - cached - inputAudio,
        INPUT_AUDIO, inputAudio,
        CACHED, cached,
        // Thinking is billed at the output price, and candidatesTokenCount leaves it out.
        OUTPUT, usage.candidatesTokenCount().orElse(0) + usage.thoughtsTokenCount().orElse(0));

    tokens.forEach((type, amount) -> counter(model, call, type).increment(amount));
    return tokens;
  }

  private static int audio(Optional<List<ModalityTokenCount>> details) {
    return details.orElse(List.of()).stream()
        .filter(detail -> detail.modality().map(MediaModality::knownEnum)
            .filter(MediaModality.Known.AUDIO::equals).isPresent())
        .mapToInt(detail -> detail.tokenCount().orElse(0))
        .sum();
  }

  private Counter counter(String model, String call, String type) {
    return Counter.builder("rag.gemini.tokens")
        .description("Tokens Gemini bills for, by price")
        .tags("model", model, "call", call, "type", type)
        .register(meterRegistry);
  }
}
