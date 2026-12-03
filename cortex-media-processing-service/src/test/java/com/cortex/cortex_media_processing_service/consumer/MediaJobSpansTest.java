package com.cortex.cortex_media_processing_service.consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.ProcessBuilder.Redirect;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.apache.kafka.common.KafkaException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;

import com.cortex.cortex_common.dto.FileIngestionEventDTO;
import com.cortex.cortex_common.dto.PipelineEventDTO;
import com.cortex.cortex_common.kafka.CompletionTriggerLostException;
import com.cortex.cortex_common.model.FileMetadata;
import com.cortex.cortex_common.model.FileStatusEnum;
import com.cortex.cortex_common.model.MediaChunk;
import com.cortex.cortex_common.model.PipelineEventEnum;
import com.cortex.cortex_common.repository.FileMetadataRepository;
import com.cortex.cortex_common.repository.MediaChunkRepository;
import com.cortex.cortex_media_processing_service.config.MediaProcessingConfig;
import com.cortex.cortex_media_processing_service.service.GcsStorageService;
import com.cortex.cortex_media_processing_service.service.MediaProcessingService;
import com.fasterxml.jackson.databind.ObjectMapper;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import io.micrometer.common.KeyValue;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;

/**
 * What a media job shows in Tempo: one span for the job, its stages as children, the fileId on
 * every span so a search finds the trace, and an error only where a failure escaped. The job span's
 * error is also what the pipeline dashboard counts as a failed job, so a job that ends normally
 * (a rejected upload, a deleted file, a lost trigger) must not carry one.
 *
 * <p>Runs the real job, ffprobe and ffmpeg included, as {@link MediaJobUploadFailuresTest} does,
 * with a registry that records every observation instead of exporting it. Upload spans are left
 * out of every check here. Skipped when ffmpeg or ffprobe is missing, as in CI.
 */
class MediaJobSpansTest {

  private static final String JOB = "media.job";

  private static final String UPLOAD = "media.chunk.upload";

  private static final String LISTENER = "test kafka listener";

  @TempDir
  static Path videoDir;

  private static Path video;

  /** The same video with its moov atom at the end, so the job remuxes it: normalisation runs. */
  private static Path moovAtEnd;

  /** A copy per test, so a test that spoils the file spoils only its own. */
  @TempDir
  Path testDir;

  private final List<Observation.Context> started = new CopyOnWriteArrayList<>();

  private final List<Observation.Context> stopped = new CopyOnWriteArrayList<>();

  private final ObservationRegistry registry = ObservationRegistry.create();

  {
    registry.observationConfig().observationHandler(new ObservationHandler<>() {
      @Override
      public boolean supportsContext(Observation.Context context) {
        return true;
      }

      @Override
      public void onStart(Observation.Context context) {
        started.add(context);
      }

      @Override
      public void onStop(Observation.Context context) {
        stopped.add(context);
      }
    });
  }

  private final Logger cortexLogger = (Logger) LoggerFactory.getLogger("com.cortex");

  private final List<ILoggingEvent> captured = new CopyOnWriteArrayList<>();

  /** Freezes each event as it arrives — logback reads MDC lazily, from whoever asks first. */
  private final AppenderBase<ILoggingEvent> appender = new AppenderBase<>() {
    @Override
    protected void append(ILoggingEvent event) {
      event.prepareForDeferredProcessing();
      captured.add(event);
    }
  };

  private final GcsStorageService gcsStorageService = mock(GcsStorageService.class);

  private final MediaChunkRepository mediaChunkRepository = mock(MediaChunkRepository.class);

  private final FileMetadataRepository fileMetadataRepository = mock(FileMetadataRepository.class);

  @SuppressWarnings("unchecked")
  private final KafkaTemplate<String, Object> kafkaTemplate = mock(KafkaTemplate.class);

  private final MediaProcessingService mediaProcessingService = new MediaProcessingService(
      gcsStorageService, mediaChunkRepository, fileMetadataRepository, kafkaTemplate, new ObjectMapper(), registry);

  private final ThreadPoolTaskExecutor executor = new MediaProcessingConfig().mediaProcessingExecutor();

  private final MediaEventConsumer consumer = new MediaEventConsumer(executor, mediaProcessingService);

  private final UUID fileId = UUID.randomUUID();

  private final String objectName = "uploads/media/" + fileId + ".mp4";

  /** Stands in for Spring Kafka's listener observation, current while the listener hands off. */
  private Observation listener;

  @BeforeAll
  static void makeVideo() throws Exception {
    assumeTrue(runs("ffmpeg", "-version") && runs("ffprobe", "-version"), "needs ffmpeg and ffprobe");
    video = videoDir.resolve("talk.mp4");
    // As in MediaJobUploadFailuresTest: h264 with the moov atom first, so no normalisation.
    Process ffmpeg = new ProcessBuilder("ffmpeg", "-hide_banner", "-y",
        "-f", "lavfi", "-i", "testsrc=duration=130:size=160x120:rate=5",
        "-f", "lavfi", "-i", "sine=frequency=440:duration=130",
        "-c:v", "libx264", "-preset", "ultrafast", "-g", "5", "-pix_fmt", "yuv420p",
        "-c:a", "aac", "-shortest", "-movflags", "+faststart", video.toString())
        .redirectErrorStream(true).redirectOutput(Redirect.DISCARD).start();
    assertThat(ffmpeg.waitFor(60, TimeUnit.SECONDS)).as("the test video was made").isTrue();
    assertThat(ffmpeg.exitValue()).isZero();

    moovAtEnd = videoDir.resolve("talk-moov-at-end.mp4");
    Process copy = new ProcessBuilder("ffmpeg", "-hide_banner", "-y", "-i", video.toString(), "-c", "copy",
        moovAtEnd.toString())
        .redirectErrorStream(true).redirectOutput(Redirect.DISCARD).start();
    assertThat(copy.waitFor(60, TimeUnit.SECONDS)).as("the moov-at-end video was made").isTrue();
    assertThat(copy.exitValue()).isZero();
  }

  @BeforeEach
  void setUp() throws Exception {
    ReflectionTestUtils.setField(mediaProcessingService, "maxDurationInSeconds", 3600.0);
    ReflectionTestUtils.setField(mediaProcessingService, "pipelineEventsTopic", "pipeline-events");

    useVideo(video);
    when(fileMetadataRepository.findById(fileId)).thenReturn(Optional.of(FileMetadata.builder()
        .id(fileId)
        .fileDisplayName("talk.mp4")
        .bucketName("cortex-dev-bucket")
        .objectName(objectName)
        .fileSize(Files.size(video))
        .fileStatus(FileStatusEnum.UPLOADED)
        .contentType("video/mp4")
        .userId("user-1")
        .build()));
    when(fileMetadataRepository.updateChunkingResult(any(), any(), anyInt(), anyDouble(), anyBoolean(), anyBoolean(),
        any(), any())).thenReturn(1);
    when(kafkaTemplate.send(any(), any(), any())).thenAnswer(invocation -> CompletableFuture.completedFuture(null));
    when(kafkaTemplate.send(anyString(), any())).thenAnswer(invocation -> CompletableFuture.completedFuture(null));
    when(mediaChunkRepository.save(any(MediaChunk.class))).thenAnswer(invocation -> withId(invocation.getArgument(0)));
    when(gcsStorageService.uploadChunk(anyString(), any(Path.class)))
        .thenAnswer(invocation -> "chunks/" + invocation.<Path>getArgument(1).getFileName());

    appender.start();
    cortexLogger.addAppender(appender);
  }

  @AfterEach
  void tearDown() throws IOException {
    cortexLogger.detachAppender(appender);
    executor.shutdown();
    MDC.clear();
    Path workDir = Paths.get("/tmp/media-processing-service-chunks", objectName);
    if (Files.exists(workDir)) {
      try (Stream<Path> paths = Files.walk(workDir)) {
        paths.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
      }
    }
  }

  // ---- A job that succeeds ----

  @Test
  void aSucceedingJob_isOneJobSpan_withItsStagesAsStoppedChildren() throws Exception {
    runTheJob();

    Observation.Context job = theOne(JOB);
    assertThat(job.getError()).as("the job's error").isNull();
    assertThat(names(spans())).as("the job and its stages")
        .containsExactlyInAnyOrder(JOB, "media.probe", "media.chunking", "media.cleanup");
    assertThat(spans()).filteredOn(span -> !span.getName().equals(JOB))
        .allSatisfy(stage -> assertThat(parentOf(stage)).as(stage.getName() + "'s parent").isSameAs(job));
  }

  @Test
  void aJob_isAChildOfTheListenersObservation_soTheUploadIsOneTrace() throws Exception {
    runTheJob();

    assertThat(parentOf(theOne(JOB))).isSameAs(listener.getContext());
  }

  @Test
  void everySpan_carriesTheFileIdOnTheSpan_andNoIdAsAMetricTag() throws Exception {
    // A Tempo search by fileId needs it on the span. As a low-cardinality key it would become a
    // Prometheus tag: one time series per file.
    runTheJob();

    assertThat(spans()).isNotEmpty().allSatisfy(span -> {
      assertThat(span.getHighCardinalityKeyValue("fileId")).as(span.getName() + "'s fileId")
          .extracting(KeyValue::getValue).isEqualTo(fileId.toString());
      assertThat(span.getLowCardinalityKeyValues().stream().map(KeyValue::getValue))
          .as(span.getName() + "'s metric tags").doesNotContain(fileId.toString(), objectName, "user-1");
    });
  }

  @Test
  void spanNames_holdNoIdOrObjectName_soEveryFileSharesOneTimerPerStage() throws Exception {
    runTheJob();

    assertThat(spans()).isNotEmpty().allSatisfy(span -> {
      for (String name : Arrays.asList(span.getName(), span.getContextualName())) {
        if (name != null) {
          assertThat(name).doesNotContain(fileId.toString()).doesNotContain(objectName);
        }
      }
    });
  }

  // ---- Failures: recorded on the span they escape from ----

  @Test
  void chunkingThatFails_marksTheChunkingSpanAndTheJobSpan_andNoStageBeforeOrAfterIt() throws Exception {
    spoilTheFileAfterTheProbe();

    // ---- Act ----
    runTheJob();

    // ---- Assert ----
    Throwable jobError = theOne(JOB).getError();
    assertThat(jobError).as("the job's error").isNotNull().hasMessageContaining("FFmpeg process failed");
    assertThat(theOne("media.chunking").getError()).as("the chunking span's error").isSameAs(jobError);
    assertThat(theOne("media.probe").getError()).as("the probe, which succeeded").isNull();
    assertThat(names(spans())).as("no stage after the failure").doesNotContain("media.cleanup");
  }

  @Test
  void aJobThatFailsBeforeAnyStage_marksTheJobSpan_andHasNoStageSpans() throws Exception {
    when(gcsStorageService.getPresignedUrl(anyString())).thenThrow(new IllegalStateException("GCS unreachable"));

    runTheJob();

    assertThat(theOne(JOB).getError()).hasMessage("GCS unreachable");
    assertThat(names(spans())).containsExactly(JOB);
  }

  @Test
  void aFailingJob_handsItsBoundaryTheSameException_unwrapped_andStillFailsTheFile() throws Exception {
    // The boundary's ERROR line and the dashboard's root cause both read this exception's type.
    doThrow(new UncheckedIOException("readHead failed", new IOException("GCS unreachable")))
        .when(gcsStorageService).readHead(anyString(), anyInt());

    runTheJob();

    List<ILoggingEvent> errors = captured.stream().filter(line -> line.getLevel() == Level.ERROR).toList();
    assertThat(errors).as("ERROR lines from our code").hasSize(1);
    assertThat(errors.get(0).getThrowableProxy().getClassName()).isEqualTo(UncheckedIOException.class.getName());
    assertThat(theOne(JOB).getError()).isInstanceOf(UncheckedIOException.class);
    verify(fileMetadataRepository).markForCleanup(fileId, FileStatusEnum.TERMINAL_STATUSES);
  }

  @Test
  void afterAFailedJob_everyStartedSpanIsStopped_orTempoNeverReceivesIt() throws Exception {
    spoilTheFileAfterTheProbe();

    runTheJob();

    assertThat(theOne(JOB).getError()).as("the job failed").isNotNull();
    assertThat(started).as("every observation started is stopped").containsExactlyInAnyOrderElementsOf(stopped);
  }

  // ---- Not failures: the job ends normally, and its span says so ----

  @Test
  void aFileTooLong_isRejectedWithoutAnError_soTheDashboardDoesNotCountTheUsersInputAsOurFailure()
      throws Exception {
    ReflectionTestUtils.setField(mediaProcessingService, "maxDurationInSeconds", 60.0); // the video is 130 s

    runTheJob();

    assertThat(theOne(JOB).getError()).as("the job's error").isNull();
    assertThat(theOne("media.probe").getError()).as("the probe's error").isNull();
    assertThat(names(spans())).as("nothing after the probe").doesNotContain("media.chunking");
  }

  @Test
  void aFileDeletedWhileItsJobWaited_endsTheJobWithoutAnError_andNoStages() throws Exception {
    when(fileMetadataRepository.findById(fileId)).thenReturn(Optional.empty());

    runTheJob();

    assertThat(theOne(JOB).getError()).as("the job's error").isNull();
    assertThat(names(spans())).containsExactly(JOB);
  }

  @Test
  void aFailedNormalisation_marksOnlyItsOwnSpan_underTheJob_becauseTheJobCarriesOnWithoutPlayback()
      throws Exception {
    useVideo(moovAtEnd); // moov at the end: the job remuxes, on the normalisation thread
    doThrow(new IOException("GCS refused the playback file"))
        .when(gcsStorageService).uploadFile(anyString(), any(Path.class), anyString());

    runTheJob();

    Observation.Context job = theOne(JOB);
    Observation.Context normalisation = theOne("media.normalisation");
    assertThat(normalisation.getError()).as("the normalisation span's error")
        .hasMessage("GCS refused the playback file");
    assertThat(parentOf(normalisation)).as("its parent, across the thread").isSameAs(job);
    assertThat(job.getError()).as("the job's error").isNull();
  }

  @Test
  void aPassthroughFile_hasNoNormalisationSpan_notAnEmptyOne() throws Exception {
    runTheJob(); // moov first, h264: played as it is

    assertThat(names(spans())).doesNotContain("media.normalisation");
  }

  @Test
  void aLostCompletionTrigger_endsTheJobWithoutAnError_becauseTheSweepCompletesTheFile() throws Exception {
    // ADR-0015: the chunks are saved; only the CHUNKING_COMPLETE send failed. The file is not
    // failed, so the dashboard must not count this job as one.
    when(kafkaTemplate.send(any(), any(), any())).thenAnswer(invocation -> {
      PipelineEventDTO event = invocation.getArgument(2);
      return event.getEventType() == PipelineEventEnum.CHUNKING_COMPLETE
          ? CompletableFuture.failedFuture(new KafkaException("broker unreachable"))
          : CompletableFuture.completedFuture(null);
    });

    runTheJob();

    assertThat(captured).as("the trigger was really lost")
        .anyMatch(line -> line.getThrowableProxy() != null
            && line.getThrowableProxy().getClassName().equals(CompletionTriggerLostException.class.getName()));
    assertThat(theOne(JOB).getError()).as("the job's error").isNull();
  }

  // ---- Helpers ----

  /** Hands the event to the listener inside an observation, as Spring Kafka does, then waits for the job. */
  private void runTheJob() throws Exception {
    listener = Observation.start(LISTENER, registry);
    try (Observation.Scope scope = listener.openScope()) {
      consumer.consume(FileIngestionEventDTO.builder().fileId(fileId).objectName(objectName).userId("user-1").build());
    }
    listener.stop(); // as the real one does when consume returns, long before the job ends
    ThreadPoolExecutor pool = executor.getThreadPoolExecutor();
    pool.shutdown();
    assertThat(pool.awaitTermination(3, TimeUnit.MINUTES)).as("the job finished").isTrue();
  }

  /** The job's stopped spans: everything but the test's listener and the upload workers. */
  private List<Observation.Context> spans() {
    return stopped.stream()
        .filter(span -> !span.getName().equals(LISTENER) && !span.getName().equals(UPLOAD))
        .toList();
  }

  private Observation.Context theOne(String name) {
    List<Observation.Context> named = spans().stream().filter(span -> span.getName().equals(name)).toList();
    assertThat(named).as("spans named " + name).hasSize(1);
    return named.get(0);
  }

  private static List<String> names(List<Observation.Context> spans) {
    return spans.stream().map(Observation.Context::getName).toList();
  }

  private static Object parentOf(Observation.Context span) {
    return span.getParentObservation() == null ? null : span.getParentObservation().getContextView();
  }

  private void useVideo(Path file) throws IOException {
    byte[] bytes = Files.readAllBytes(file);
    when(gcsStorageService.getPresignedUrl(anyString())).thenReturn(file.toString());
    when(gcsStorageService.readHead(anyString(), anyInt()))
        .thenAnswer(invocation -> Arrays.copyOf(bytes, Math.min(bytes.length, invocation.getArgument(1))));
  }

  /**
   * Zeroes the served copy once the probe has read it, so ffmpeg's chunking exits non-zero. readHead
   * runs between the two (it looks for the moov atom) and still answers with the real head.
   */
  private void spoilTheFileAfterTheProbe() throws IOException {
    Path spoiled = testDir.resolve("spoiled.mp4");
    Files.copy(video, spoiled);
    byte[] head = Files.readAllBytes(video);
    when(gcsStorageService.getPresignedUrl(anyString())).thenReturn(spoiled.toString());
    when(gcsStorageService.readHead(anyString(), anyInt())).thenAnswer(invocation -> {
      Files.write(spoiled, new byte[head.length]);
      return Arrays.copyOf(head, Math.min(head.length, invocation.getArgument(1)));
    });
  }

  private static MediaChunk withId(MediaChunk chunk) {
    chunk.setId(UUID.randomUUID());
    return chunk;
  }

  private static boolean runs(String... command) {
    try {
      Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(Redirect.DISCARD)
          .start();
      return process.waitFor(10, TimeUnit.SECONDS) && process.exitValue() == 0;
    } catch (IOException e) {
      return false;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }
}
