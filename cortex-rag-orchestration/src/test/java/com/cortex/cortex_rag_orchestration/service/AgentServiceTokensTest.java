package com.cortex.cortex_rag_orchestration.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.google.genai.metadata.GoogleGenAiUsage;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionResult;

import com.cortex.cortex_common.dto.AnswerSegmentDTO;
import com.cortex.cortex_rag_orchestration.service.conversation.ConversationHistory;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.genai.types.GenerateContentResponseUsageMetadata;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * A chat question reports the tokens Gemini bills for, over every model round it took. We count
 * them ourselves because Spring AI's metric leaves out cached input, which costs a tenth of normal
 * input, and shows thinking only inside its total.
 *
 * <p>The chat model is a fake. The usage it reports is built the way Spring AI's Gemini model
 * builds it. The agent makes one model call per second, so tests with several rounds take seconds.
 */
class AgentServiceTokensTest {

  /** The agent's two loops: the browser's streamed answer, and the one that answers at the end. */
  enum Loop {
    STREAMING, BLOCKING
  }

  private static final String MODEL = "gemini-2.5-flash";

  private static final String USER_ID = "user-1";

  private static final UUID CONVERSATION_ID = UUID.fromString("8a6b1c1e-55a0-4c0e-8a55-6f7f4f1f2a3b");

  private static final List<Message> QUESTION = List.of(new UserMessage("What does Docker use?"));

  private static final String ANSWER = "Docker uses namespaces";

  private static final String ANSWER_JSON = "[{\"text\":\"" + ANSWER + "\",\"cites\":[]}]";

  /** 1,000 in; 200 of answer and 300 of thinking out. */
  private static final String ONE_ROUND = """
      {"promptTokenCount": 1000, "candidatesTokenCount": 200, "thoughtsTokenCount": 300,
       "totalTokenCount": 1500}""";

  private final MeterRegistry meterRegistry = new SimpleMeterRegistry();

  private final ChatModel chatModel = mock(ChatModel.class);

  private final ToolCallingManager toolCallingManager = mock(ToolCallingManager.class);

  private final AttachmentLoader attachmentLoader = mock(AttachmentLoader.class);

  private final AgentService agentService = new AgentService(chatModel, toolCallingManager,
      new LibraryTools(mock(SearchService.class), mock(SourceFormatter.class), mock(ConversationHistory.class)),
      attachmentLoader, new ObjectMapper(), new GeminiTokens(meterRegistry, MODEL));

  @BeforeEach
  void setUp() {
    when(attachmentLoader.load(any(), any(), any(), any())).thenReturn(new LoadedAttachments(List.of(), "", List.of()));
    when(toolCallingManager.executeToolCalls(any(), any()))
        .thenReturn(ToolExecutionResult.builder().conversationHistory(QUESTION).build());
  }

  @ParameterizedTest
  @EnumSource(Loop.class)
  void thinking_countsAsOutput_becauseItIsBilledAtTheOutputPrice(Loop loop) {
    theModelReplies(answer(ONE_ROUND));

    ask(loop);

    // Output is the total less the input: 1,500 - 1,000.
    assertTokens(1_000, 0, 500);
  }

  @ParameterizedTest
  @EnumSource(Loop.class)
  void cachedInput_countsAsCached_andNotAgainAsInput(Loop loop) {
    // Gemini's prompt count includes the cached tokens.
    theModelReplies(answer("""
        {"promptTokenCount": 10000, "cachedContentTokenCount": 8000, "candidatesTokenCount": 500,
         "thoughtsTokenCount": 1500, "totalTokenCount": 12000}"""));

    ask(loop);

    assertTokens(2_000, 8_000, 2_000);
  }

  @ParameterizedTest
  @EnumSource(Loop.class)
  void aToolRoundThenAnAnswer_countsBothRounds(Loop loop) {
    theModelReplies(
        toolRequest("""
            {"promptTokenCount": 1000, "candidatesTokenCount": 20, "thoughtsTokenCount": 80,
             "totalTokenCount": 1100}"""),
        answer("""
            {"promptTokenCount": 3800, "candidatesTokenCount": 200, "thoughtsTokenCount": 300,
             "totalTokenCount": 4300}"""));

    assertThat(ask(loop)).containsExactly(ANSWER);

    assertTokens(4_800, 0, 600);
  }

  @ParameterizedTest
  @EnumSource(Loop.class)
  void aTurnStoppedAtTheCap_countsEveryCallItMade_theLastIncluded(Loop loop) {
    // A model that only ever asks for a tool, so the loop runs until its own limit stops it.
    AtomicInteger calls = new AtomicInteger();
    when(chatModel.stream(any(Prompt.class))).thenAnswer(call -> {
      calls.incrementAndGet();
      return Flux.just(toolRequest(ONE_ROUND));
    });
    when(chatModel.call(any(Prompt.class))).thenAnswer(call -> {
      calls.incrementAndGet();
      return toolRequest(ONE_ROUND);
    });

    boolean stoppedAtTheCap = loop == Loop.BLOCKING
        ? agentService.answer(QUESTION, USER_ID, List.of(), CONVERSATION_ID).hitIterationCap()
        : !agentService.answerStream(QUESTION, USER_ID, List.of(), CONVERSATION_ID, event -> {
        });

    assertThat(stoppedAtTheCap).as("the turn ended at the cap").isTrue();
    assertThat(calls.get()).as("model calls").isGreaterThan(1);
    assertTokens(1_000 * calls.get(), 0, 500 * calls.get());
  }

  @ParameterizedTest
  @EnumSource(Loop.class)
  void aRoundWithNoUsage_stillDeliversItsAnswer_andCountsNothing(Loop loop) {
    theModelReplies(answer(null));

    assertThat(ask(loop)).containsExactly(ANSWER);

    assertTokens(0, 0, 0);
  }

  @Test
  void usageOnSeveralFrames_isCountedOnce_becauseEachFrameRepeatsTheRoundSoFar() {
    when(chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(
        frame("[{\"text\":\"Docker uses", """
            {"promptTokenCount": 1000, "candidatesTokenCount": 50, "totalTokenCount": 1050}"""),
        frame(" namespaces\",\"cites\":[]}]", ONE_ROUND),
        // A last frame without numbers must not wipe the ones before it.
        frame("", null)));

    assertThat(ask(Loop.STREAMING)).containsExactly(ANSWER);

    assertTokens(1_000, 0, 500);
  }

  @Test
  void aStreamThatFailsPartway_countsTheLastUsageItReported_becauseGeminiBillsIt() {
    IllegalStateException geminiDown = new IllegalStateException("Gemini unavailable");
    // The pause lets the agent read the frame first: Reactor reports a failure ahead of frames
    // that are still waiting to be read.
    when(chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(frame("[{\"text\":\"Docker", ONE_ROUND))
        .concatWith(Mono.delay(Duration.ofMillis(300)).then(Mono.error(geminiDown))));

    assertThatThrownBy(() -> ask(Loop.STREAMING)).isSameAs(geminiDown);

    assertTokens(1_000, 0, 500);
  }

  @Test
  void aClientThatLeavesMidAnswer_stillHasItsTokensCounted_becauseGeminiDidTheWork() {
    IllegalStateException clientLeft = new IllegalStateException("client left");
    // Still writing when the client goes: the stream never ends by itself.
    when(chatModel.stream(any(Prompt.class)))
        .thenReturn(Flux.just(answer(ONE_ROUND)).concatWith(Flux.never()));

    assertThatThrownBy(() -> agentService.answerStream(QUESTION, USER_ID, List.of(), CONVERSATION_ID, event -> {
      if (event instanceof SegmentEvent) {
        throw clientLeft;
      }
    })).isSameAs(clientLeft);

    assertTokens(1_000, 0, 500);
  }

  @Test
  void aStreamThatFailsBeforeAnyUsage_propagatesAsItIs_andCountsNothing() {
    IllegalStateException geminiDown = new IllegalStateException("Gemini unavailable");
    when(chatModel.stream(any(Prompt.class))).thenReturn(Flux.error(geminiDown));

    assertThatThrownBy(() -> ask(Loop.STREAMING)).isSameAs(geminiDown);

    assertTokens(0, 0, 0);
  }

  @Test
  void theUserAndTheConversation_areNeverMetricTags_becauseEachValueIsANewTimeSeries() {
    theModelReplies(answer(ONE_ROUND));

    ask(Loop.STREAMING);

    assertThat(meterRegistry.getMeters()).flatExtracting(meter -> meter.getId().getTags())
        .isNotEmpty()
        .extracting(Tag::getValue)
        .doesNotContain(USER_ID, CONVERSATION_ID.toString());
  }

  /** One reply per model call, in order, whichever loop asks. */
  private void theModelReplies(ChatResponse... replies) {
    Iterator<ChatResponse> remaining = List.of(replies).iterator();
    when(chatModel.stream(any(Prompt.class))).thenAnswer(call -> Flux.just(remaining.next()));
    when(chatModel.call(any(Prompt.class))).thenAnswer(call -> remaining.next());
  }

  /** @return the text of each segment the user got */
  private List<String> ask(Loop loop) {
    if (loop == Loop.BLOCKING) {
      return agentService.answer(QUESTION, USER_ID, List.of(), CONVERSATION_ID).answer().stream()
          .map(AnswerSegmentDTO::getText).toList();
    }

    List<String> texts = new ArrayList<>();
    agentService.answerStream(QUESTION, USER_ID, List.of(), CONVERSATION_ID, event -> {
      if (event instanceof SegmentEvent segment) {
        texts.add(segment.segment().getText());
      }
    });
    return texts;
  }

  private static ChatResponse answer(String usage) {
    return frame(ANSWER_JSON, usage);
  }

  private static ChatResponse toolRequest(String usage) {
    return response(AssistantMessage.builder().content("")
        .toolCalls(List.of(new AssistantMessage.ToolCall("call-1", "function", "search_library", "{\"query\":\"docker\"}")))
        .build(), usage);
  }

  private static ChatResponse frame(String text, String usage) {
    return response(new AssistantMessage(text), usage);
  }

  /** @param usage Gemini's usageMetadata object, or null for a reply without one */
  private static ChatResponse response(AssistantMessage message, String usage) {
    GenerateContentResponseUsageMetadata reported = usage == null ? null
        : GenerateContentResponseUsageMetadata.fromJson(usage);
    return new ChatResponse(List.of(new Generation(message)),
        ChatResponseMetadata.builder().model(MODEL).usage(GoogleGenAiUsage.from(reported)).build());
  }

  private void assertTokens(double input, double cached, double output) {
    assertThat(counted("input")).as("input").isEqualTo(input);
    assertThat(counted("cached")).as("cached").isEqualTo(cached);
    assertThat(counted("output")).as("output").isEqualTo(output);
    assertThat(counted("input_audio")).as("input_audio: a question is text").isZero();
  }

  private double counted(String type) {
    return meterRegistry.find("rag.gemini.tokens").tags("model", MODEL, "call", "chat", "type", type).counters()
        .stream().mapToDouble(Counter::count).sum();
  }
}
