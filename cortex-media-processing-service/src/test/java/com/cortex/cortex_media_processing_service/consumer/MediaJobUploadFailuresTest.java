package com.cortex.cortex_media_processing_service.consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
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
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import org.apache.kafka.common.KafkaException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;

import com.cortex.cortex_common.dto.ChunkUploadedEventDTO;
import com.cortex.cortex_common.dto.FileIngestionEventDTO;
import com.cortex.cortex_common.dto.PipelineEventDTO;
import com.cortex.cortex_common.kafka.CompletionTriggerLostException;
import com.cortex.cortex_common.model.FileMetadata;
import com.cortex.cortex_common.model.FileStatusEnum;
import com.cortex.cortex_common.model.MediaChunk;
import com.cortex.cortex_common.model.PipelineEventEnum;
import com.cortex.cortex_common.repository.FileMetadataRepository;
import com.cortex.cortex_common.repository.MediaChunkRepository;
import com.cortex.cortex_common.utils.BackgroundTask;
import com.cortex.cortex_media_processing_service.config.MediaProcessingConfig;
import com.cortex.cortex_media_processing_service.service.GcsStorageService;
import com.cortex.cortex_media_processing_service.service.MediaProcessingService;
import com.fasterxml.jackson.databind.ObjectMapper;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.AppenderBase;
import io.micrometer.observation.ObservationRegistry;

/**
 * The real job on a real video: what fails it, and what doesn't.
 *
 * <p>The upload workers are work the job waits for, through cleanup: a chunk that can't be uploaded
 * must fail the job, not leave a hole in the file (ADR-0014). Cleanup tries a failed chunk once
 * more, so a chunk that fails once still completes. A failed send depends on its kind (ADR-0014,
 * 2026-10-30): a glass box event is a WARN and the job goes on; a completion trigger is one WARN
 * of its own type, since the sweep completes the file.
 *
 * <p>Runs the real job, ffprobe and ffmpeg included, on a 130 s video made by ffmpeg: three 60 s
 * chunk pairs. GCS, Kafka and the repositories are fakes. Skipped when ffmpeg or ffprobe is
 * missing, as in CI.
 */
class MediaJobUploadFailuresTest {

  @TempDir
  static Path videoDir;

  private static Path video;

  /** The same video with its moov atom at the end, so the job remuxes it: normalisation runs. */
  private static Path moovAtEnd;

  private final Logger cortexLogger = (Logger) LoggerFactory.getLogger("com.cortex");

  /** Thread-safe: on a failed job, its watcher still logs after the job ends. */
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
      gcsStorageService, mediaChunkRepository, fileMetadataRepository, kafkaTemplate, new ObjectMapper(),
      ObservationRegistry.NOOP);

  private final ThreadPoolTaskExecutor executor = new MediaProcessingConfig().mediaProcessingExecutor();

  private final MediaEventConsumer consumer = new MediaEventConsumer(executor, mediaProcessingService);

  private final UUID fileId = UUID.randomUUID();

  private final String objectName = "uploads/media/" + fileId + ".mp4";

  @BeforeAll
  static void makeVideo() throws Exception {
    assumeTrue(runs("ffmpeg", "-version") && runs("ffprobe", "-version"), "needs ffmpeg and ffprobe");
    video = videoDir.resolve("talk.mp4");
    // -g 5: a keyframe every second, so `-c copy` can cut the video at each 60 s mark, as it does
    // the audio. faststart puts the moov atom first, so the job plays it as it is (no normalisation).
    Process ffmpeg = new ProcessBuilder("ffmpeg", "-hide_banner", "-y",
        "-f", "lavfi", "-i", "testsrc=duration=130:size=160x120:rate=5",
        "-f", "lavfi", "-i", "sine=frequency=440:duration=130",
        "-c:v", "libx264", "-preset", "ultrafast", "-g", "5", "-pix_fmt", "yuv420p",
        "-c:a", "aac", "-shortest", "-movflags", "+faststart", video.toString())
        .redirectErrorStream(true).redirectOutput(Redirect.DISCARD).start();
    assertThat(ffmpeg.waitFor(60, TimeUnit.SECONDS)).as("the test video was made").isTrue();
    assertThat(ffmpeg.exitValue()).isZero();

    moovAtEnd = videoDir.resolve("talk-moov-at-end.mp4");
    // No faststart: ffmpeg writes the moov atom last by default.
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
    // The file is not terminal, so the write changes its row (FileMetadataRepositoryTest).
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
    // Only if a test failed: the job deletes its own work directory.
    Path workDir = workDir();
    if (Files.exists(workDir)) {
      try (Stream<Path> paths = Files.walk(workDir)) {
        paths.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
      }
    }
  }

  @Test
  void aChunkThatFailsTwice_failsTheJob_insteadOfCompletingTheFileWithAHole() throws Exception {
    // ---- Arrange: chunk 1's media-chunk-uploaded send fails after its row was saved. Cleanup's
    // retry then saves the row again, which the real table refuses (uq_media_chunk_file_chunk) ----
    Set<Integer> savedChunks = ConcurrentHashMap.newKeySet();
    when(mediaChunkRepository.save(any(MediaChunk.class))).thenAnswer(invocation -> {
      MediaChunk chunk = invocation.getArgument(0);
      if (!savedChunks.add(chunk.getChunkIndex())) {
        throw new DataIntegrityViolationException("duplicate key value violates \"uq_media_chunk_file_chunk\"");
      }
      return withId(chunk);
    });
    when(kafkaTemplate.send(anyString(), any())).thenAnswer(invocation -> {
      ChunkUploadedEventDTO event = invocation.getArgument(1);
      return event.getChunkIndex() == 1
          ? CompletableFuture.failedFuture(new KafkaException("broker unreachable"))
          : CompletableFuture.completedFuture(null);
    });

    // ---- Act ----
    runTheJob();

    // ---- Assert: one ERROR line, from the job's boundary, with the first cause ----
    List<ILoggingEvent> errors = linesAt(Level.ERROR);
    assertThat(errors).as("ERROR lines from our code").hasSize(1);
    ILoggingEvent error = errors.get(0);
    assertThat(error.getLoggerName()).as("logged by the job's boundary").isEqualTo(BackgroundTask.class.getName());
    assertThat(error.getMDCPropertyMap()).containsEntry("fileId", fileId.toString());
    assertThat(causeChainContains(error.getThrowableProxy(), "broker unreachable"))
        .as("the first failure is the cause, not the retry's duplicate key").isTrue();

    // ---- and the file is not completed with chunk 1 missing ----
    verify(fileMetadataRepository, never()).updateChunkingResult(any(), any(), anyInt(), anyDouble(), anyBoolean(),
        anyBoolean(), any(), any());
    assertThat(pipelineEventsSent()).as("pipeline events sent")
        .doesNotContain(PipelineEventEnum.CHUNKING_COMPLETE);

    // ---- and a failed job cleans up after itself, as a successful one does ----
    assertThat(workDir()).as("the work directory").doesNotExist();
  }

  @Test
  void aChunkThatFailsOnce_isUploadedByCleanupsRetry_andTheFileCompletes() throws Exception {
    // ---- Arrange: one GCS blip on chunk 1's audio ----
    AtomicBoolean failedOnce = new AtomicBoolean();
    when(gcsStorageService.uploadChunk(anyString(), any(Path.class))).thenAnswer(invocation -> {
      Path chunk = invocation.getArgument(1);
      if (chunk.getFileName().toString().equals("audio_chunk_001.wav") && failedOnce.compareAndSet(false, true)) {
        throw new IOException("GCS blip");
      }
      return "chunks/" + chunk.getFileName();
    });

    // ---- Act ----
    runTheJob();

    // ---- Assert: the file completes with all three chunks; the blip is a WARN, not an error ----
    assertThat(failedOnce).as("the blip happened").isTrue();
    assertThat(linesAt(Level.ERROR)).as("ERROR lines from our code").isEmpty();
    assertThat(linesAt(Level.WARN)).as("WARN lines")
        .anySatisfy(warning -> assertThat(warning.getFormattedMessage()).contains("audio_chunk_001.wav"));
    verify(fileMetadataRepository).updateChunkingResult(eq(fileId), eq(FileStatusEnum.CHUNKED), eq(3), anyDouble(),
        eq(true), eq(true), eq("h264"), eq(FileStatusEnum.TERMINAL_STATUSES));
    assertThat(workDir()).as("the work directory").doesNotExist();
  }

  @Test
  void theLastChunkFailingOnce_isRetriedToo_andTheFileCompletes() throws Exception {
    // ---- Arrange: one GCS blip on the last audio chunk. The watcher queues a chunk only when the
    // next one appears, so the last one is queued by cleanup's first sweep and uploads after it:
    // its failure comes too late for that sweep to retry ----
    AtomicBoolean failedOnce = new AtomicBoolean();
    when(gcsStorageService.uploadChunk(anyString(), any(Path.class))).thenAnswer(invocation -> {
      Path chunk = invocation.getArgument(1);
      if (chunk.getFileName().toString().equals("audio_chunk_002.wav") && failedOnce.compareAndSet(false, true)) {
        throw new IOException("GCS blip");
      }
      return "chunks/" + chunk.getFileName();
    });

    // ---- Act ----
    runTheJob();

    // ---- Assert: retried after the uploads, so the file completes with all three chunks ----
    assertThat(failedOnce).as("the blip happened").isTrue();
    assertThat(linesAt(Level.ERROR)).as("ERROR lines from our code").isEmpty();
    assertThat(linesAt(Level.WARN)).as("WARN lines")
        .anySatisfy(warning -> assertThat(warning.getFormattedMessage()).contains("audio_chunk_002.wav"));
    verify(fileMetadataRepository).updateChunkingResult(eq(fileId), eq(FileStatusEnum.CHUNKED), eq(3), anyDouble(),
        eq(true), eq(true), eq("h264"), eq(FileStatusEnum.TERMINAL_STATUSES));
    assertThat(workDir()).as("the work directory").doesNotExist();
  }

  @Test
  void theLastChunkFailingTwice_isNotUploadedAgain_afterTheJobEnds() throws Exception {
    // ---- Arrange: the last audio chunk never uploads, so the job fails at cleanup's last check.
    // Its watcher still holds that chunk, and queues it when its loop ends ----
    AtomicInteger lastChunkUploads = new AtomicInteger();
    when(gcsStorageService.uploadChunk(anyString(), any(Path.class))).thenAnswer(invocation -> {
      Path chunk = invocation.getArgument(1);
      if (chunk.getFileName().toString().equals("audio_chunk_002.wav")) {
        lastChunkUploads.incrementAndGet();
        throw new IOException("GCS refuses this chunk");
      }
      return "chunks/" + chunk.getFileName();
    });

    // ---- Act: run the job, then give any thread it left running the time to act ----
    runTheJob();
    int whenTheJobEnded = lastChunkUploads.get();
    Thread.sleep(2_000); // the watcher polls every 0.5 s, the dispatcher every 1 s

    // ---- Assert: once, and cleanup's retry; nothing after the job ended ----
    assertThat(whenTheJobEnded).as("uploads of the last chunk while the job ran").isEqualTo(2);
    assertThat(lastChunkUploads.get()).as("uploads of the last chunk, 2 s after the job ended").isEqualTo(2);
  }

  @Test
  void aFailedProbeCompleteSend_isOneWarn_andTheJobStillChunks() throws Exception {
    // ---- Arrange: only the glass box event after the probe can't be sent ----
    failOnlyTheSendOf(PipelineEventEnum.PROBE_COMPLETE);

    // ---- Act ----
    runTheJob();

    // ---- Assert: the timeline lost one event; the file did not ----
    assertThat(linesAt(Level.ERROR)).as("ERROR lines from our code").isEmpty();
    assertThat(linesAt(Level.WARN)).as("WARN lines about the lost event")
        .filteredOn(warning -> warning.getFormattedMessage().contains("PROBE_COMPLETE"))
        .hasSize(1);
    verify(fileMetadataRepository).updateChunkingResult(eq(fileId), eq(FileStatusEnum.CHUNKED), eq(3), anyDouble(),
        eq(true), eq(true), eq("h264"), eq(FileStatusEnum.TERMINAL_STATUSES));
    assertThat(pipelineEventsSent()).as("pipeline events sent").contains(PipelineEventEnum.CHUNKING_COMPLETE);
  }

  @Test
  void aFailedChunkingCompleteSend_isOneWarn_ofTheTriggerType() throws Exception {
    // ---- Arrange: the chunks are saved; only the trigger that announces them can't be sent ----
    failOnlyTheSendOf(PipelineEventEnum.CHUNKING_COMPLETE);

    // ---- Act ----
    runTheJob();

    // ---- Assert: no ERROR; one WARN, from the job's boundary, that says a trigger was lost ----
    assertThat(linesAt(Level.ERROR)).as("ERROR lines from our code").isEmpty();
    ILoggingEvent warning = boundaryWarning();
    assertThat(warning.getFormattedMessage()).as("the media job's boundary").contains("media job");
    assertThat(triggerLostWithCause(warning.getThrowableProxy(), "broker unreachable"))
        .as("a CompletionTriggerLostException, with the send's exception under it").isTrue();

    // ---- and the file is not failed: its work is saved, and it stays CHUNKED ----
    verify(fileMetadataRepository).updateChunkingResult(eq(fileId), eq(FileStatusEnum.CHUNKED), eq(3), anyDouble(),
        eq(true), eq(true), eq("h264"), eq(FileStatusEnum.TERMINAL_STATUSES));
    verify(fileMetadataRepository, never()).markForCleanup(any(), any());
    assertThat(pipelineEventsSent()).as("pipeline events sent").doesNotContain(PipelineEventEnum.PIPELINE_FAILED);
  }

  @Test
  void aFailedReadOfTheHead_failsTheFile_withOneErrorAndOnePipelineFailed() throws Exception {
    // ---- Arrange: the file is not terminal, so marking it changes its row ----
    failTheReadOfTheHead();
    when(fileMetadataRepository.markForCleanup(fileId, FileStatusEnum.TERMINAL_STATUSES)).thenReturn(1);

    // ---- Act ----
    runTheJob();

    // ---- Assert: the file is marked, the timeline says so, and the boundary logs it once ----
    verify(fileMetadataRepository).markForCleanup(fileId, FileStatusEnum.TERMINAL_STATUSES);
    assertThat(pipelineEvents()).as("PIPELINE_FAILED events")
        .filteredOn(event -> event.getEventType() == PipelineEventEnum.PIPELINE_FAILED)
        .singleElement()
        .extracting(PipelineEventDTO::getMessage)
        .isEqualTo("Processing stopped because of an error on our side. Delete this file and upload it again.");
    List<ILoggingEvent> errors = linesAt(Level.ERROR);
    assertThat(errors).as("ERROR lines from our code").hasSize(1);
    assertThat(errors.get(0).getLoggerName()).as("logged by the job's boundary")
        .isEqualTo(BackgroundTask.class.getName());
    assertThat(errors.get(0).getMDCPropertyMap()).containsEntry("fileId", fileId.toString());
  }

  @Test
  void aMarkingThatThrows_isSuppressed_underTheJobsOwnFailure() throws Exception {
    // ---- Arrange: the job fails, and so does the write that marks its file ----
    failTheReadOfTheHead();
    when(fileMetadataRepository.markForCleanup(fileId, FileStatusEnum.TERMINAL_STATUSES))
        .thenThrow(new DataAccessResourceFailureException("database down"));

    // ---- Act ----
    runTheJob();

    // ---- Assert: one ERROR, about the job's own failure, with the marking's under it ----
    List<ILoggingEvent> errors = linesAt(Level.ERROR);
    assertThat(errors).as("ERROR lines from our code").hasSize(1);
    IThrowableProxy logged = errors.get(0).getThrowableProxy();
    assertThat(logged.getClassName()).as("the job's own failure").isEqualTo(UncheckedIOException.class.getName());
    assertThat(logged.getSuppressed()).as("the marking's failure, suppressed")
        .extracting(IThrowableProxy::getMessage).containsExactly("database down");
    assertThat(pipelineEventsSent()).as("pipeline events sent").doesNotContain(PipelineEventEnum.PIPELINE_FAILED);
  }

  @Test
  void aFailedNormalisationCompleteSend_isOneWarn_ofTheTriggerType() throws Exception {
    // ---- Arrange: moov at the end, so the job remuxes; only the trigger after it can't be sent ----
    useVideo(moovAtEnd);
    failOnlyTheSendOf(PipelineEventEnum.NORMALISATION_COMPLETE);

    // ---- Act ----
    runTheJob();

    // ---- Assert: no ERROR; one WARN, from the normalisation thread's boundary, that says a trigger was lost ----
    assertThat(linesAt(Level.ERROR)).as("ERROR lines from our code").isEmpty();
    ILoggingEvent warning = boundaryWarning();
    assertThat(warning.getFormattedMessage()).as("the normalisation thread's boundary").contains("normalisation");
    assertThat(triggerLostWithCause(warning.getThrowableProxy(), "broker unreachable"))
        .as("a CompletionTriggerLostException, with the send's exception under it").isTrue();

    // ---- and chunking, on its own thread, still finished ----
    assertThat(pipelineEventsSent()).as("pipeline events sent").contains(PipelineEventEnum.CHUNKING_COMPLETE);
  }

  /** Where the job keeps its chunks and playback file while it runs. */
  private Path workDir() {
    return Paths.get("/tmp/media-processing-service-chunks", objectName);
  }

  /** GCS serves this video: the job streams it, and reads its head to find the moov atom. */
  private void useVideo(Path file) throws IOException {
    byte[] bytes = Files.readAllBytes(file);
    when(gcsStorageService.getPresignedUrl(anyString())).thenReturn(file.toString());
    when(gcsStorageService.readHead(anyString(), anyInt()))
        .thenAnswer(invocation -> Arrays.copyOf(bytes, Math.min(bytes.length, invocation.getArgument(1))));
  }

  private void failOnlyTheSendOf(PipelineEventEnum failing) {
    when(kafkaTemplate.send(any(), any(), any())).thenAnswer(invocation -> {
      PipelineEventDTO event = invocation.getArgument(2);
      return event.getEventType() == failing
          ? CompletableFuture.failedFuture(new KafkaException("broker unreachable"))
          : CompletableFuture.completedFuture(null);
    });
  }

  private void runTheJob() throws Exception {
    consumer.consume(FileIngestionEventDTO.builder().fileId(fileId).objectName(objectName).userId("user-1").build());
    ThreadPoolExecutor pool = executor.getThreadPoolExecutor();
    pool.shutdown();
    assertThat(pool.awaitTermination(3, TimeUnit.MINUTES)).as("the job finished").isTrue();
  }

  private List<PipelineEventEnum> pipelineEventsSent() {
    return pipelineEvents().stream().map(PipelineEventDTO::getEventType).toList();
  }

  private List<PipelineEventDTO> pipelineEvents() {
    ArgumentCaptor<Object> sent = ArgumentCaptor.forClass(Object.class);
    verify(kafkaTemplate, atLeastOnce()).send(any(), any(), sent.capture());
    return sent.getAllValues().stream()
        .filter(PipelineEventDTO.class::isInstance)
        .map(PipelineEventDTO.class::cast)
        .toList();
  }

  /** The read that looks for the moov atom, after the probe: a failure there fails the job. */
  private void failTheReadOfTheHead() {
    doThrow(new UncheckedIOException("readHead failed", new IOException("GCS unreachable")))
        .when(gcsStorageService).readHead(anyString(), anyInt());
  }

  private List<ILoggingEvent> linesAt(Level level) {
    return captured.stream().filter(logged -> logged.getLevel() == level).toList();
  }

  /** The one WARN a boundary logged: other code may WARN too, so only BackgroundTask's lines count. */
  private ILoggingEvent boundaryWarning() {
    List<ILoggingEvent> warnings = linesAt(Level.WARN).stream()
        .filter(logged -> logged.getLoggerName().equals(BackgroundTask.class.getName()))
        .toList();
    assertThat(warnings).as("WARN lines from a boundary").hasSize(1);
    return warnings.get(0);
  }

  private static MediaChunk withId(MediaChunk chunk) {
    chunk.setId(UUID.randomUUID());
    return chunk;
  }

  /** The logged exception may be a wrapper; the original is somewhere in its causes. */
  private static boolean causeChainContains(IThrowableProxy proxy, String message) {
    for (IThrowableProxy current = proxy; current != null; current = current.getCause()) {
      if (message.equals(current.getMessage())) {
        return true;
      }
    }
    return false;
  }

  /** Somewhere in the chain: the trigger type, with the send's own exception as its cause. */
  private static boolean triggerLostWithCause(IThrowableProxy proxy, String message) {
    for (IThrowableProxy current = proxy; current != null; current = current.getCause()) {
      if (current.getClassName().equals(CompletionTriggerLostException.class.getName())) {
        return current.getCause() != null && message.equals(current.getCause().getMessage());
      }
    }
    return false;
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
