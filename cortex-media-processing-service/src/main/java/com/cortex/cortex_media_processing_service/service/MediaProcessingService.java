package com.cortex.cortex_media_processing_service.service;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.ClosedWatchServiceException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;

import com.cortex.cortex_common.dto.ChunkUploadedEventDTO;
import com.cortex.cortex_common.dto.MediaFileManifestDTO;
import com.cortex.cortex_common.dto.PipelineEventDTO;
import com.cortex.cortex_common.kafka.CompletionTriggerLostException;
import com.cortex.cortex_common.kafka.KafkaSends;
import com.cortex.cortex_common.model.FileMetadata;
import com.cortex.cortex_common.model.FileStatusEnum;
import com.cortex.cortex_common.model.MediaChunk;
import com.cortex.cortex_common.model.PipelineEventEnum;
import com.cortex.cortex_common.model.UploadRejectReasonEnum;
import com.cortex.cortex_common.repository.FileMetadataRepository;
import com.cortex.cortex_common.repository.MediaChunkRepository;
import com.cortex.cortex_common.utils.BackgroundTask;
import com.cortex.cortex_media_processing_service.service.processing.ChunkPair;
import com.cortex.cortex_media_processing_service.service.processing.MediaProcessingContext;
import com.cortex.cortex_media_processing_service.service.processing.UploadStatus;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.context.ContextSnapshot;
import io.micrometer.context.ContextSnapshotFactory;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
@RequiredArgsConstructor
public class MediaProcessingService {

  private final GcsStorageService gcsStorageService;

  private final MediaChunkRepository mediaChunkRepository;

  private final FileMetadataRepository fileMetadataRepository;

  private final KafkaTemplate<String, Object> kafkaTemplate;

  private final ObjectMapper objectMapper;

  private final ObservationRegistry observationRegistry;

  @Value("${app.kafka.topic.pipeline-events}")
  private String pipelineEventsTopic;

  @Value("${cortex.media.max-duration-seconds}")
  private double maxDurationInSeconds;

  private static final int MAX_CONCURRENT_UPLOADS = 5;
  private static final int MAX_CONCURRENT_NORMALISATIONS = 2;

  private static final int AUDIO_CHUNK_DURATION_S = 60;
  private static final int FFMPEG_PROCESSING_TIMEOUT_M = 30;

  private static final double SILENCE_FLOOR_DB = -50.0;

  private static final String TEMP_DIRECTORY = "/tmp/media-processing-service-chunks";

  private static enum NormalisationEnum {
    PASSTHROUGH,
    REMUX,
    TRANSCODE_VIDEO,
    TRANSCODE_AUDIO
  }

  private static final Pattern MAX_VOLUME = Pattern.compile("max_volume:\\s*(-?[\\d.]+)");

  private final Semaphore uploadSlots = new Semaphore(MAX_CONCURRENT_UPLOADS);
  private final Semaphore normalisationSlots = new Semaphore(MAX_CONCURRENT_NORMALISATIONS);

  /**
   * Runs one media job. Throws whatever goes wrong: the caller wraps this in BackgroundTask, the
   * job's boundary, which is the one place its failures are reported (ADR-0014). A failure fails the
   * file first, here: after runJob's finally, so the job's own threads have stopped.
   */
  public void processMedia(String objectName, UUID fileId, String userId) throws Exception {
    // Started by hand, not observeChecked: that marks every exception, and a lost trigger is no
    // failure. Marked, the dashboard would count a file the sweep completes as a failed one.
    Observation job = stage("media.job", fileId).start();
    // Closed in finally, not by try-with-resources: failFile's PIPELINE_FAILED stays under the job.
    Observation.Scope scope = job.openScope();
    try {
      runJob(objectName, fileId, userId);
    } catch (CompletionTriggerLostException e) {
      throw e; // Not failed: its work is saved, and the sweep completes the file (ADR-0015).
    } catch (Exception e) {
      job.error(e);
      failFile(fileId, e);
      throw e;
    } finally {
      scope.close();
      job.stop();
    }
  }

  /**
   * A span and a timer for one part of the job. The fileId is high-cardinality: on the span, so
   * Tempo finds the file's trace from it, and never a metric tag (one time series per file).
   */
  private Observation stage(String name, UUID fileId) {
    return Observation.createNotStarted(name, observationRegistry)
        .highCardinalityKeyValue("fileId", fileId.toString());
  }

  /**
   * Marks the file failed and, when that moved it, puts PIPELINE_FAILED on its timeline. The status
   * is written here, not by the event's consumer: it must not depend on Kafka.
   */
  private void failFile(UUID fileId, Exception failure) {
    try {
      if (fileMetadataRepository.markForCleanup(fileId, FileStatusEnum.TERMINAL_STATUSES) == 0) {
        log.info("Job failed, but the file is already terminal or deleted: not marked");
        return;
      }
    } catch (RuntimeException e) { // Suppressed, never thrown: it must not replace the job's own failure.
      failure.addSuppressed(e);
      return;
    }
    sendGlassBoxEvent(fileId.toString(), PipelineEventDTO.builder().fileId(fileId)
        .eventType(PipelineEventEnum.PIPELINE_FAILED).message(PipelineEventEnum.FAILED_BY_ERROR_MESSAGE).build());
  }

  private void runJob(String objectName, UUID fileId, String userId) throws Exception {
    log.info("Beginning chunking for file: {}", objectName);

    MediaProcessingContext ctx = null;
    Process ffmpegProcess = null;
    Thread normalisationThread = null;
    FutureTask<Void> watcher = null;
    FutureTask<Void> dispatcher = null;

    try {
      String streamUrl = gcsStorageService.getPresignedUrl(objectName);

      // No row: deleted while this job waited (FOR_DELETION is hidden from JPA). Normal, so INFO, not an error.
      FileMetadata fileMetadata = fileMetadataRepository.findById(fileId).orElse(null);
      if (fileMetadata == null) {
        log.info("File is gone or being deleted: job not run");
        return;
      }

      // Failed or rejected while this job waited in the queue: there is nothing left to do.
      if (fileMetadata.getFileStatus().isTerminal()) {
        log.info("File is already {}: job not run", fileMetadata.getFileStatus());
        return;
      }

      MediaFileManifestDTO manifestDTO = stage("media.probe", fileId)
          .observeChecked(() -> probeMediaFile(streamUrl, fileId));
      if (manifestDTO.isCorrupted()) {
        // WARN: a rejected upload is the user's input, not our failure.
        log.warn("Media file is corrupted: {}", objectName);
        gcsStorageService.deleteObject(objectName);
        if (!markRejected(fileMetadata, UploadRejectReasonEnum.CORRUPTED))
          return;

        sendGlassBoxEvent(fileId.toString(),
            PipelineEventDTO.builder().fileId(fileId).eventType(PipelineEventEnum.UPLOAD_REJECTED)
                .message("This file appears to be corrupted and cannot be processed. It will be deleted.")
                .metadata(Map.of(
                    "contentType", fileMetadata.getContentType(),
                    "objectName", fileMetadata.getObjectName(),
                    "bucketName", fileMetadata.getBucketName(),
                    "fileStatus", FileStatusEnum.REJECTED.name()))
                .build());

        return;
      }

      if (manifestDTO.getDuration_s() > maxDurationInSeconds) {
        gcsStorageService.deleteObject(objectName);
        if (!markRejected(fileMetadata, UploadRejectReasonEnum.TOO_LONG))
          return;
        log.info("[MediaProcessingService] File too long: {}", objectName);

        PipelineEventDTO pipelineEventDTO = PipelineEventDTO.builder().fileId(fileMetadata.getId())
            .eventType(PipelineEventEnum.UPLOAD_REJECTED)
            .message("File is too long to be processed. Please upload a file shorter than "
                + (maxDurationInSeconds / 60) + " minutes. This file with duration of "
                + Math.round(manifestDTO.getDuration_s() / 60) + " minutes will be deleted.")
            .metadata(Map.of(
                "contentType", fileMetadata.getContentType(),
                "durationInSeconds", manifestDTO.getDuration_s(),
                "objectName", fileMetadata.getObjectName(),
                "bucketName", fileMetadata.getBucketName(),
                "fileStatus", FileStatusEnum.REJECTED.name()))
            .build();

        sendGlassBoxEvent(fileId.toString(), pipelineEventDTO);

        return;
      }

      // moovAtFront
      BooleanSupplier moovAtFront = () -> isMoovBeforeMdat(gcsStorageService.readHead(objectName, 4 << 20)); // 4mB
                                                                                                             // slice

      // decideNormalisationStrategy
      NormalisationEnum plan = decideNormalisationStrategy(fileMetadata.getContentType(), manifestDTO, moovAtFront);

      Path workDir = createWorkingDir(objectName);
      log.info("Created working directory: {}", workDir.toString());
      log.info("Created working directory: {}", workDir.getFileName().toString());

      ctx = new MediaProcessingContext(
          fileId,
          objectName,
          userId,
          workDir,
          manifestDTO);

      MediaProcessingContext processContext = ctx;

      String videoPattern = workDir.resolve("chunks").resolve("video_chunk_%03d.mp4").toString();
      String audioPattern = workDir.resolve("chunks").resolve("audio_chunk_%03d.wav").toString();

      if (plan.equals(NormalisationEnum.PASSTHROUGH)) {
        fileMetadataRepository.updatePlaybackReady(fileId, objectName);
      } else {
        normalisationThread = Thread.startVirtualThread(BackgroundTask.of("normalisation", () -> {
          normalisationSlots.acquire();
          try {
            // The sends stay outside the catch below: a failed send is not a failed
            // normalisation, so it goes to the boundary and leaves playback as it is.
            sendGlassBoxEvent(fileId.toString(),
                PipelineEventDTO.builder().fileId(fileId).eventType(PipelineEventEnum.NORMALISATION_STARTED)
                    .message("Generating playback version").build());

            try {
              // Inside the try: a failure escapes the span, which records it, before the catch keeps it.
              stage("media.normalisation", fileId).observeChecked(() -> {
                Path local = null;
                if (plan.equals(NormalisationEnum.REMUX)) {
                  local = remuxFile(streamUrl, workDir);
                } else if (plan.equals(NormalisationEnum.TRANSCODE_AUDIO)) {
                  local = transcodeAudio(streamUrl, workDir);
                } else {
                  local = transcodeVideo(streamUrl, workDir);
                }

                String extension = plan.equals(NormalisationEnum.TRANSCODE_AUDIO) ? ".m4a" : ".mp4";
                String contentType = plan.equals(NormalisationEnum.TRANSCODE_AUDIO) ? "audio/mp4" : "video/mp4";
                String destinationObjectName = "playback/" + fileId + extension;
                gcsStorageService.uploadFile(destinationObjectName, local, contentType);

                fileMetadataRepository.updatePlaybackReady(fileId, destinationObjectName);
                Files.deleteIfExists(local);
              });
            } catch (Exception e) { // Carrying on is correct: the file stays searchable, only playback is lost.
              if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
              }
              log.error("Normalisation failed for {}", fileId, e);
              // Persist the terminal playback state BEFORE announcing, so any
              // consumer reacting to NORMALIZATION_FAILED reads UNAVAILABLE.
              fileMetadataRepository.updatePlaybackUnavailable(fileId);
              sendTrigger(fileId.toString(),
                  PipelineEventDTO.builder().fileId(fileId).eventType(PipelineEventEnum.NORMALISATION_FAILED)
                      .message("Playback version could not be generated").build());
              return;
            }

            sendTrigger(fileId.toString(),
                PipelineEventDTO.builder().fileId(fileId).eventType(PipelineEventEnum.NORMALISATION_COMPLETE)
                    .message("Playback version is ready").build());
          } finally {
            normalisationSlots.release();
          }
        }));
      }

      // Tasks the job waits for (ADR-0014, 2026-10-16): a failure comes back to it through get().
      // Not BackgroundTask, so they carry the trace themselves; every upload worker the
      // dispatcher starts takes its trace from the dispatcher's thread.
      ContextSnapshot jobTrace = ContextSnapshotFactory.builder().build().captureAll();
      watcher = new FutureTask<>(jobTrace.wrap(() -> {
        MDC.put("fileId", fileId.toString()); // a new thread has no MDC
        startDirectoryWatcher(processContext);
        return null;
      }));
      dispatcher = new FutureTask<>(jobTrace.wrap(() -> {
        MDC.put("fileId", fileId.toString());
        startUploadDispatcher(processContext);
        return null;
      }));
      Thread.startVirtualThread(watcher);
      Thread.startVirtualThread(dispatcher);
      List<Future<Void>> helpers = List.of(watcher, dispatcher);

      processContext.getLastChunkTimeMS().set(System.currentTimeMillis());

      processContext.getTotalChunks().set(0);

      PipelineEventDTO pipelineEventDTO = PipelineEventDTO.builder().fileId(fileId)
          .eventType(PipelineEventEnum.CHUNKING_STARTED).message("Chunking started").build();
      sendGlassBoxEvent(fileId.toString(), pipelineEventDTO);

      Process chunking = startFFmpegChunkingProcess(streamUrl, videoPattern, audioPattern,
          processContext.getManifestDTO());
      ffmpegProcess = chunking;

      Thread.startVirtualThread(BackgroundTask.of("ffmpeg output reader", () -> monitorFFmpegOutput(chunking)));

      // From ffmpeg's start to its exit. The uploads overlap it, under the job's span, not this one.
      stage("media.chunking", fileId).observeChecked(() -> {
        waitForFFmpegCompletion(chunking, processContext.getLastChunkTimeMS(), helpers);

        int exitCode = chunking.exitValue();
        if (exitCode != 0) {
          throw new Exception("FFmpeg process failed with exit code: " + exitCode);
        }
      });

      log.info("FFmpeg process completed successfully");

      stage("media.cleanup", fileId).observeChecked(() -> cleanUpWorkingDir(processContext, helpers));

      processContext.getIsRunning().set(false);

      int totalChunksCount = processContext.getTotalChunks().get();

      // Persist the chunking result NOW via a targeted update — deliberately NOT a
      // full save, so it leaves playbackObjectName alone (the normalization thread
      // owns that column). This makes totalChunks durable before CHUNKING_COMPLETE
      // fires and before embeddings finish, so the completion check can read it.
      if (fileMetadataRepository.updateChunkingResult(fileId, FileStatusEnum.CHUNKED, totalChunksCount,
          manifestDTO.getDuration_s(), manifestDTO.isHasVideo(), manifestDTO.isHasAudio(),
          manifestDTO.getVideoCodec(), FileStatusEnum.TERMINAL_STATUSES) == 0) {
        log.info("Chunking done, but the file became terminal or was deleted: no CHUNKING_COMPLETE");
        return;
      }
      log.info("[MediaProcessingService] Set totalChunks = {} for fileId: {}", totalChunksCount, fileId);

      sendTrigger(fileId.toString(),
          PipelineEventDTO.builder().fileId(fileId).eventType(PipelineEventEnum.CHUNKING_COMPLETE)
              .message("Media chunking finished successfully").metadata(Map.of("totalChunks", totalChunksCount))
              .build());

      log.info("Media processing completed.");

    } finally {
      // On success and on failure alike: a failed job leaves no process, upload or file behind.
      if (ctx != null) {
        if (ffmpegProcess != null) {
          ffmpegProcess.destroyForcibly(); // a no-op once it has exited
        }
        ctx.getUploadQueue().clear();
        ctx.getIsRunning().set(false);
        // The watcher can queue a chunk on its last pass, so the queue is cleared again once it has
        // stopped: nothing of this job uploads after the job ends.
        awaitStopped(watcher);
        ctx.getUploadQueue().clear();
        awaitStopped(dispatcher); // not running, nothing queued: it leaves its loop within one poll
        // shortcut: waits for every job's uploads; correct while one file is processed at a time.
        // A per-job count replaces it (per-job-upload-wait.md).
        uploadSlots.acquireUninterruptibly(MAX_CONCURRENT_UPLOADS);
        uploadSlots.release(MAX_CONCURRENT_UPLOADS);
        if (normalisationThread != null) {
          try {
            normalisationThread.join(); // it writes into the work directory
          } catch (InterruptedException e) { // Carry on: a throw here would hide the job's own failure.
            Thread.currentThread().interrupt();
          }
        }
        // Recursive (not deleteIfExists, which throws on a non-empty dir): a failed
        // normalisation can leave a partial normalized.* file.
        deleteRecursively(ctx.getWorkDir());
      }
    }
  }

  private NormalisationEnum decideNormalisationStrategy(String contentType, MediaFileManifestDTO manifestDTO,
      BooleanSupplier moovAtFront) {
    if ("audio/mpeg".equalsIgnoreCase(contentType) || "video/webm".equalsIgnoreCase(contentType)) {
      return NormalisationEnum.PASSTHROUGH;
    } else if ("audio/wav".equalsIgnoreCase(contentType)) {
      return NormalisationEnum.TRANSCODE_AUDIO;
    } else if ("video/mp4".equalsIgnoreCase(contentType)) {
      if (!manifestDTO.isHasVideo())
        return NormalisationEnum.PASSTHROUGH;
      if (!"h264".equalsIgnoreCase(manifestDTO.getVideoCodec())) {
        return NormalisationEnum.TRANSCODE_VIDEO;
      } else {
        return moovAtFront.getAsBoolean() ? NormalisationEnum.PASSTHROUGH : NormalisationEnum.REMUX;
      }
    } else {
      throw new IllegalStateException("This is bad");
    }
  }

  private boolean isAudioSilent(String streamUrl) throws InterruptedException {
    log.info("Checking if audio is silent: {}", streamUrl);
    Double maxVolume = null;

    try {
      ProcessBuilder processBuilder = new ProcessBuilder("ffmpeg", "-hide_banner", "-nostats",
          "-i", streamUrl, "-vn", "-af", "volumedetect", "-f", "null", "-");

      Process process = processBuilder.start();

      try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getErrorStream()))) {
        String line;
        while ((line = reader.readLine()) != null) {
          Matcher matcher = MAX_VOLUME.matcher(line);
          if (matcher.find()) {
            maxVolume = Double.parseDouble(matcher.group(1));
          }
        }
        process.waitFor();
      } finally {
        process.destroyForcibly(); // a no-op once it has exited
      }

      if (maxVolume == null)
        return false;

      return maxVolume < SILENCE_FLOOR_DB;
    } catch (IOException | NumberFormatException e) { // "Not silent": a wasted transcription beats a lost one.
      log.warn("Could not check if audio is silent; treating it as not silent", e);
      return false;
    }
  }

  private static boolean isMoovBeforeMdat(byte[] head) {
    long position = 0;
    while (position + 8 <= head.length) {
      long size = readSize(head, (int) position);
      String name = readName(head, (int) position);

      if ("moov".equalsIgnoreCase(name))
        return true;
      if ("mdat".equalsIgnoreCase(name))
        return false;

      if (size < 8)
        return false;
      position += size;
    }

    return false;
  }

  private static long readSize(byte[] data, int position) {
    return ((long) (data[position] & 0xFF) << 24)
        | ((long) (data[position + 1] & 0xFF) << 16)
        | ((long) (data[position + 2] & 0xFF) << 8)
        | ((long) (data[position + 3] & 0xFF));
  }

  private static String readName(byte[] data, int position) {
    return new String(data, position + 4, 4, StandardCharsets.US_ASCII);
  }

  private MediaFileManifestDTO probeMediaFile(String streamUrl, UUID fileId) throws Exception {
    log.info("Probing media file: {}", streamUrl);

    sendGlassBoxEvent(fileId.toString(),
        PipelineEventDTO.builder().fileId(fileId).eventType(PipelineEventEnum.PROBE_STARTED)
            .message("Analyzing media file").build());

    ProcessBuilder processBuilder = new ProcessBuilder("ffprobe", "-v", "error", "-print_format", "json",
        "-show_format", "-show_streams",
        streamUrl);

    Process process = processBuilder.start();
    JsonNode root;
    int exitCode;
    try {
      root = objectMapper.readTree(process.getInputStream());
      exitCode = process.waitFor();
    } finally {
      process.destroyForcibly(); // a no-op once it has exited
    }
    if (exitCode != 0) {
      throw new Exception("FFprobe process failed with exit code: " + exitCode);
    }

    boolean video = false;
    boolean audio = false;

    boolean audioStreamExists = false;
    JsonNode realVideoStream = null;

    double duration_s = 0.0;

    duration_s = root.path("format").path("duration").asDouble(0.0);

    for (JsonNode stream : root.path("streams")) {
      String codecType = stream.path("codec_type").asText();

      if (codecType.equals("audio")) {
        audioStreamExists = true;
      } else if (codecType.equals("video")) {
        int attachedPic = stream.path("disposition").path("attached_pic").asInt(0);
        if (attachedPic != 1)
          realVideoStream = stream;
      }
    }

    audio = audioStreamExists && !isAudioSilent(streamUrl);
    video = realVideoStream != null;

    String videoCodec = video ? realVideoStream.path("codec_name").asText() : null;

    log.info("FFprobe process completed successfully, video: {}, audio: {}", video, audio);

    sendGlassBoxEvent(fileId.toString(),
        PipelineEventDTO.builder().fileId(fileId).eventType(PipelineEventEnum.PROBE_COMPLETE)
            .message("Media analyzed")
            .metadata(Map.of(
                "hasVideo", video,
                "hasAudio", audio,
                "videoCodec", videoCodec == null ? "" : videoCodec,
                "durationSeconds", duration_s))
            .build());

    return MediaFileManifestDTO.builder().duration_s(duration_s).hasVideo(video).hasAudio(audio)
        .videoCodec(videoCodec).build();
  }

  private Process startFFmpegChunkingProcess(String streamUrl, String videoPattern, String audioPattern,
      MediaFileManifestDTO manifest) throws Exception {

    log.info("Starting FFmpeg process for media file: {}", streamUrl);

    List<String> commandList = new ArrayList<>(List.of("ffmpeg", "-hide_banner", "-y", "-i", streamUrl));

    if (manifest.isHasVideo()) {
      commandList.addAll(List.of(
          "-map", "0:v:0",
          "-map", "0:a:0?",
          "-c", "copy",
          "-f", "segment",
          "-segment_time", String.valueOf(AUDIO_CHUNK_DURATION_S),
          "-reset_timestamps", "1",
          videoPattern));
    }

    if (manifest.isHasAudio()) {
      commandList.addAll(List.of(
          "-map", "0:a:0",
          "-c:a", "pcm_s16le",
          "-f", "segment",
          "-segment_time", String.valueOf(AUDIO_CHUNK_DURATION_S),
          "-reset_timestamps", "1",
          audioPattern));
    }

    log.info("Starting FFmpeg with command: {}", String.join(" ", commandList));

    ProcessBuilder processBuilder = new ProcessBuilder(commandList);
    processBuilder.redirectErrorStream(true);

    return processBuilder.start();
  }

  /**
   * REMUX: h264 already, just move the moov atom to the front (faststart) so the
   * browser can seek without downloading the whole file. `-c copy` = no
   * re-encode.
   * Returns the local output file (caller uploads it + sets
   * playback_object_name).
   */
  private Path remuxFile(String streamUrl, Path workDir) throws Exception {
    Path output = workDir.resolve("normalized.mp4");
    List<String> command = List.of("ffmpeg", "-hide_banner", "-y", "-i", streamUrl,
        "-map", "0:v:0", "-map", "0:a:0?",
        "-c", "copy",
        "-movflags", "+faststart",
        output.toString());
    runNormalization(command, "REMUX");
    return output;
  }

  /**
   * TRANSCODE_VIDEO: re-encode a non-h264 codec (HEVC/AV1) to browser-playable
   * h264. `-pix_fmt yuv420p` is mandatory — iPhone HEVC is often 10-bit HDR, and
   * without forcing 8-bit 4:2:0 the h264 output still won't play in Chrome.
   */
  private Path transcodeVideo(String streamUrl, Path workDir) throws Exception {
    Path output = workDir.resolve("normalized.mp4");
    List<String> command = List.of("ffmpeg", "-hide_banner", "-y", "-i", streamUrl,
        "-map", "0:v:0", "-map", "0:a:0?",
        "-c:v", "libx264", "-preset", "veryfast", "-crf", "23", "-pix_fmt", "yuv420p",
        "-c:a", "aac", "-b:a", "128k",
        "-movflags", "+faststart",
        "-threads", "2",
        output.toString());
    runNormalization(command, "TRANSCODE_VIDEO");
    return output;
  }

  /**
   * TRANSCODE_AUDIO: WAV (uncompressed) to AAC/m4a — a ~10:1 storage/bandwidth
   * win.
   */
  private Path transcodeAudio(String streamUrl, Path workDir) throws Exception {
    Path output = workDir.resolve("normalized.m4a");
    List<String> command = List.of("ffmpeg", "-hide_banner", "-y", "-i", streamUrl,
        "-map", "0:a:0", "-vn",
        "-c:a", "aac", "-b:a", "192k",
        "-movflags", "+faststart",
        output.toString());
    runNormalization(command, "TRANSCODE_AUDIO");
    return output;
  }

  /**
   * Runs a normalization ffmpeg command to completion (single output file, no
   * streaming chunks). Drains output on a virtual thread so the pipe buffer can't
   * block ffmpeg, enforces the overall timeout, and throws on non-zero exit.
   */
  private void runNormalization(List<String> command, String label) throws Exception {
    log.info("Starting normalization ({}) with command: {}", label, String.join(" ", command));

    ProcessBuilder processBuilder = new ProcessBuilder(command);
    processBuilder.redirectErrorStream(true);
    Process process = processBuilder.start();

    Thread.startVirtualThread(BackgroundTask.of("normalisation output reader", () -> monitorFFmpegOutput(process)));

    boolean finished;
    try {
      finished = process.waitFor(FFMPEG_PROCESSING_TIMEOUT_M, TimeUnit.MINUTES);
    } finally {
      process.destroyForcibly(); // a no-op once it has exited; kills it on a timeout or an interrupt
    }
    if (!finished) {
      throw new Exception(
          "Normalization (" + label + ") exceeded the timeout of " + FFMPEG_PROCESSING_TIMEOUT_M + " minutes");
    }

    int exitCode = process.exitValue();
    if (exitCode != 0) {
      throw new Exception("Normalization (" + label + ") failed with exit code: " + exitCode);
    }

    log.info("Normalization ({}) completed successfully: {}", label, command.get(command.size() - 1));
  }

  private void monitorFFmpegOutput(Process process) throws IOException {
    try (BufferedReader reader = new BufferedReader(
        new InputStreamReader(process.getInputStream()))) {
      String line;
      while ((line = reader.readLine()) != null) {
        log.debug("FFmpeg debug: {}", line);
        log.info("FFmpeg info: {}", line);
        // Could parse progress here for metrics
      }
    }
  }

  private void waitForFFmpegCompletion(Process process, AtomicLong lastChunkTimeMS, List<Future<Void>> helpers)
      throws Exception {
    Instant overallDeadline = Instant.now().plus(FFMPEG_PROCESSING_TIMEOUT_M, ChronoUnit.MINUTES);
    long stallTimeoutMS = 1000 * 60 * 3;

    while (process.isAlive()) {
      // Before the stall check: a dead watcher stops the last-chunk time, which looks like a stall.
      rethrowIfFailed(helpers);

      long now = System.currentTimeMillis();

      if (Instant.now().isAfter(overallDeadline)) {
        process.destroyForcibly();
        throw new Exception(
            "FFmpeg process exceeded the overall timeout of " + FFMPEG_PROCESSING_TIMEOUT_M + " minutes");
      }

      if (now - lastChunkTimeMS.get() > stallTimeoutMS) {
        log.warn("FFmpeg process has been inactive for {} minutes, last chunk produced {} minutes ago",
            stallTimeoutMS / 1000 / 60, (now - lastChunkTimeMS.get()) / 1000 / 60);

        boolean exited = process.waitFor(1, TimeUnit.SECONDS);

        if (exited) {
          log.info("No more chunks being produced, FFmpeg process exited successfully");
          break;
        } else {
          process.destroyForcibly();
          log.warn("FFmpeg process stalled, no chunks produced in last {} minutes", stallTimeoutMS / 1000 / 60);
        }
      }

      Thread.sleep(1000);
    }
  }

  private void startDirectoryWatcher(MediaProcessingContext processContext) throws Exception {
    try (WatchService watchService = FileSystems.getDefault().newWatchService()) {

      Path chunksDir = processContext.getWorkDir().resolve("chunks");
      chunksDir.register(watchService, StandardWatchEventKinds.ENTRY_CREATE);

      Path previousVideoChunk = null;
      Path previousAudioChunk = null;

      while (processContext.getIsRunning().get() || !processContext.getUploadQueue().isEmpty()) {
        WatchKey key;
        try {
          key = watchService.poll(500, TimeUnit.MILLISECONDS);
        } catch (ClosedWatchServiceException e) { // Closed means the watcher is done: stop watching.
          break;
        }

        if (key == null)
          continue;

        for (WatchEvent<?> event : key.pollEvents()) {
          Path fileName = (Path) event.context();
          Path fullPath = chunksDir.resolve(fileName);
          String name = fileName.toString();

          processContext.getLastChunkTimeMS().set(System.currentTimeMillis());

          if (name.endsWith(".mp4")) {
            if (previousVideoChunk != null) {
              log.info("Enqueuing video chunk: {}", previousVideoChunk.getFileName());
              safeEnqueue(processContext, previousVideoChunk);
            }
            previousVideoChunk = fullPath;
          } else if (name.endsWith(".wav")) {
            if (previousAudioChunk != null) {
              log.info("Enqueuing audio chunk: {}", previousAudioChunk.getFileName());
              safeEnqueue(processContext, previousAudioChunk);
            }
            previousAudioChunk = fullPath;
          }
          log.info("uploadQueue in watcher: {}", processContext.getUploadQueue().toString());
        }

        boolean dirAccessible = key.reset();
        if (!dirAccessible) {
          // Not a failure: cleanup deletes chunks/ while this loop may still run. Mid-job, cleanup's
          // sweep still finds every chunk this missed.
          log.warn("Work directory inaccessible. Stopping watcher.");
          break;
        }
      }

      // The last chunks it holds are not queued here: cleanup's sweep queues them on success, and
      // on a failed job nothing may upload after it ends.
      log.info("Watcher stopped");
    }
  }

  private void startUploadDispatcher(MediaProcessingContext processContext) throws InterruptedException {
    while (processContext.getIsRunning().get() || !processContext.getUploadQueue().isEmpty()) {
      Path chunkPath = processContext.getUploadQueue().poll(1, TimeUnit.SECONDS);
      if (chunkPath == null)
        continue;

      uploadSlots.acquire();

      log.info("Uploading chunk: {}", chunkPath.getFileName());

      Thread.startVirtualThread(BackgroundTask.of("upload worker", () -> {
        processContext.getChunkUploadStatusMap().put(chunkPath.toString(), UploadStatus.IN_PROGRESS);
        uploadWorker(processContext, chunkPath);
      }));
    }
  }

  private void uploadWorker(MediaProcessingContext processContext, Path chunkPath) {
    // Started by hand, not observeChecked: the catch below keeps the failure, so it is recorded there.
    Observation upload = stage("media.chunk.upload", processContext.getFileId()).start();
    try (Observation.Scope scope = upload.openScope()) {
      UUID fileId = processContext.getFileId();
      String objectName = processContext.getObjectName();
      String fileName = chunkPath.getFileName().toString();
      int index = extractChunkNumber(fileName);
      String mediaType = fileName.contains("video") ? "video" : "audio";

      log.info("Uploading chunk: {}", fileName);

      // Upload event for pipeline
      sendGlassBoxEvent(fileId.toString(), PipelineEventDTO.builder().fileId(fileId)
          .eventType(PipelineEventEnum.CHUNK_UPLOAD_STARTED).chunkIndex(index)
          .message(mediaType + " chunk upload started").metadata(Map.of("mediaType", mediaType)).build());

      String gcsPath = gcsStorageService.uploadChunk(objectName, chunkPath);

      processContext.getChunkUploadStatusMap().put(chunkPath.toString(), UploadStatus.UPLOADED);

      // Upload event for pipeline
      sendGlassBoxEvent(fileId.toString(), PipelineEventDTO.builder().fileId(fileId)
          .eventType(PipelineEventEnum.CHUNK_UPLOAD_COMPLETE).chunkIndex(index)
          .message(mediaType + " chunk upload completed").metadata(Map.of("mediaType", mediaType)).build());

      ChunkPair chunkPair = processContext.getChunkPairMap().compute(index, (k, v) -> {
        if (v == null) {
          v = new ChunkPair();
          v.setStart_s(index * AUDIO_CHUNK_DURATION_S);
          v.setEnd_s(Math.min((index + 1) * AUDIO_CHUNK_DURATION_S, processContext.getManifestDTO().getDuration_s()));
        }
        if (fileName.contains("video")) {
          v.setVideoPath(gcsPath);
        } else if (fileName.contains("audio")) {
          v.setAudioPath(gcsPath);
        }
        return v;
      });

      if (chunkPair.isComplete(processContext.getManifestDTO())) {
        log.info("Chunk pair {} is complete. Processing for persistence.", index);

        MediaChunk chunk = mediaChunkRepository.save(MediaChunk.builder().fileId(fileId)
            .chunkIndex(index).startTime(chunkPair.getStart_s()).endTime(chunkPair.getEnd_s())
            .status(MediaChunk.Status.UPLOADED).userId(processContext.getUserId()).build());

        sendGlassBoxEvent(fileId.toString(),
            PipelineEventDTO.builder().fileId(fileId).chunkId(chunk.getId())
                .eventType(PipelineEventEnum.MEDIA_CHUNK_READY).chunkIndex(index)
                .message("Media chunk ready for processing").metadata(Map.of("chunkId", chunk.getId())).build());

        KafkaSends.await(kafkaTemplate.send("media-chunk-uploaded",
            ChunkUploadedEventDTO.builder().chunkId(chunk.getId()).fileId(fileId).objectName(objectName)
                .chunkIndex(index).start_s(chunkPair.getStart_s()).end_s(chunkPair.getEnd_s())
                .videoPath(chunkPair.getVideoPath()).audioPath(chunkPair.getAudioPath())
                .userId(processContext.getUserId()).build()));

        processContext.getTotalChunks().incrementAndGet();

        processContext.getChunkPairMap().remove(index);
      }

      Files.deleteIfExists(chunkPath);
    } catch (Exception e) { // Carrying on: cleanup tries the chunk once more, and fails the job if that fails too.
      if (e instanceof InterruptedException) {
        Thread.currentThread().interrupt();
      }
      upload.error(e);
      log.warn("Upload failed for {}", chunkPath, e);
      processContext.getChunkUploadStatusMap().put(chunkPath.toString(), UploadStatus.FAILED);
      processContext.getChunkUploadFailures().computeIfAbsent(chunkPath.toString(), key -> new CopyOnWriteArrayList<>())
          .add(e);
    } finally {
      upload.stop();
      uploadSlots.release();
    }
  }

  private Path createWorkingDir(String objectName) throws IOException {
    log.info("Creating work directory.");
    Path workDir = Paths.get(TEMP_DIRECTORY, objectName);
    // Chunks live in a "chunks/" subdir so the watcher can be scoped to it — the
    // normalized playback file sits at the workDir (parent) level, invisible to
    // the watcher, so it's never mistaken for a chunk. createDirectories makes
    // both.
    Files.createDirectories(workDir.resolve("chunks"));
    log.info("Created work directory successfully.");
    return workDir;
  }

  private void cleanUpWorkingDir(MediaProcessingContext processContext, List<Future<Void>> helpers) throws Exception {
    Path chunksDir = processContext.getWorkDir().resolve("chunks");
    log.info("Starting cleanup for chunks directory: {}", chunksDir);

    // 1. Sweep for any remaining chunks that weren't uploaded: the last ones, which the watcher
    // never queues, and any that failed before ffmpeg ended (their one retry).
    try (var files = Files.list(chunksDir)) {
      files.filter(path -> {
        String name = path.getFileName().toString();
        return name.endsWith(".mp4") || name.endsWith(".wav");
      })
          .filter(path -> {
            String key = path.toString();
            UploadStatus status = processContext.getChunkUploadStatusMap().get(key);
            return status == null || status == UploadStatus.PENDING || status == UploadStatus.FAILED;
          })
          .forEach(path -> {
            log.info("Found remaining chunk during cleanup: {}", path.getFileName());
            safeEnqueue(processContext, path);
          });
    }

    // 2. Wait for the queue and the running uploads.
    awaitUploads(processContext, helpers);

    // 3. Retry sweep: queue again each chunk that failed once. Most failures come here, after the
    // first sweep: ffmpeg takes seconds, the uploads minutes. Retried only now, after everything
    // else has ended, to give the problem time to pass. A chunk with two causes has had its retry.
    List<Path> failedOnce = processContext.getChunkUploadStatusMap().entrySet().stream()
        .filter(entry -> entry.getValue() == UploadStatus.FAILED)
        .filter(entry -> processContext.getChunkUploadFailures().getOrDefault(entry.getKey(), List.of()).size() == 1)
        .map(entry -> Path.of(entry.getKey()))
        .toList();
    if (!failedOnce.isEmpty()) {
      log.info("Retrying {} chunk(s) that failed once", failedOnce.size());
      failedOnce.forEach(path -> safeEnqueue(processContext, path));
      awaitUploads(processContext, helpers);
    }

    // 4. Verify all uploads completed successfully. A chunk still FAILED has had its retry: the
    // file would complete without it, so the job fails instead.
    rethrowIfFailed(helpers);
    List<String> failedChunks = processContext.getChunkUploadStatusMap().entrySet().stream()
        .filter(entry -> entry.getValue() == UploadStatus.FAILED)
        .map(Map.Entry::getKey)
        .sorted()
        .toList();

    if (!failedChunks.isEmpty()) {
      // The first failure is the cause: a retry's is often only its consequence (the row already
      // saved, so the retry hits the unique key).
      List<Exception> causes = failedChunks.stream()
          .flatMap(chunk -> processContext.getChunkUploadFailures().getOrDefault(chunk, List.of()).stream())
          .toList();
      IllegalStateException failure = new IllegalStateException(
          failedChunks.size() + " chunk(s) failed to upload, after a retry: " + failedChunks,
          causes.isEmpty() ? null : causes.get(0));
      causes.stream().skip(1).forEach(failure::addSuppressed);
      throw failure;
    }

    // 5. Delete the chunks directory recursively (NOT the parent workDir — the
    // normalized playback file lives there and may still be in use by the
    // normalization thread; the job's finally removes the parent after joining it).
    try (var paths = Files.walk(chunksDir)) {
      paths.sorted((a, b) -> b.compareTo(a)) // Reverse order: files before directories
          .forEach(path -> {
            try {
              Files.deleteIfExists(path);
            } catch (IOException e) { // Best effort: one file left in /tmp must not fail the job.
              log.warn("Failed to delete: {}", path, e);
            }
          });
    }

    log.info("Successfully cleaned up chunks directory: {}", chunksDir);
  }

  /** Waits until the upload queue is empty and every running upload has ended. */
  private void awaitUploads(MediaProcessingContext processContext, List<Future<Void>> helpers) throws Exception {
    // A dead dispatcher would never drain the queue: check for that.
    while (!processContext.getUploadQueue().isEmpty()) {
      rethrowIfFailed(helpers);
      log.info("uploadqueue in cleanup: {}", processContext.getUploadQueue().toString());
      log.info("Waiting for {} remaining uploads...", processContext.getUploadQueue().size());
      Thread.sleep(1000);
    }

    // shortcut: all semaphore slots free means every job's uploads have ended; correct while one
    // file is processed at a time. A per-job count replaces it (per-job-upload-wait.md).
    uploadSlots.acquire(MAX_CONCURRENT_UPLOADS);
    uploadSlots.release(MAX_CONCURRENT_UPLOADS);
  }

  /** For the job's finally: waits for a helper to end. Null when the job failed before it started. */
  private static void awaitStopped(Future<Void> helper) {
    if (helper == null)
      return;
    try {
      helper.get(5, TimeUnit.SECONDS);
    } catch (ExecutionException e) { // Not rethrown: it is the job's failure, already on its way, or came after it.
    } catch (TimeoutException e) { // Carry on: a throw here would hide the job's own failure.
      log.warn("A helper of the job did not stop within 5 s", e);
    } catch (InterruptedException e) { // Carry on, as above.
      Thread.currentThread().interrupt();
    }
  }

  /** get() on a finished helper throws its failure, if it had one. */
  private static void rethrowIfFailed(List<Future<Void>> helpers) throws Exception {
    for (Future<Void> helper : helpers) {
      if (helper.isDone()) {
        try {
          helper.get();
        } catch (ExecutionException e) {
          // Unwrapped, as in KafkaSends: ExecutionException only says "the task failed". The cause is the failure.
          if (e.getCause() instanceof Exception cause) {
            throw cause;
          }
          if (e.getCause() instanceof Error error) {
            throw error;
          }
          throw e;
        }
      }
    }
  }

  private void deleteRecursively(Path dir) {
    if (!Files.exists(dir))
      return;
    try (var paths = Files.walk(dir)) {
      paths.sorted((a, b) -> b.compareTo(a)) // files before their parent directories
          .forEach(path -> {
            try {
              Files.deleteIfExists(path);
            } catch (IOException e) { // Best effort: one file left in /tmp must not fail the job.
              log.warn("Failed to delete: {}", path, e);
            }
          });
    } catch (IOException e) { // Best effort, as above.
      log.warn("Failed to walk {} for deletion", dir, e);
    }
  }

  private void safeEnqueue(MediaProcessingContext processContext, Path path) {
    UploadStatus currentStatus = processContext.getChunkUploadStatusMap().get(path.toString());
    if (currentStatus == UploadStatus.UPLOADED || currentStatus == UploadStatus.IN_PROGRESS
        || currentStatus == UploadStatus.PENDING) {
      log.info("Chunk {} is already being processed or uploaded or is pending. Skipping.", path.getFileName());
      return;
    }
    processContext.getChunkUploadStatusMap().put(path.toString(), UploadStatus.PENDING);
    processContext.getUploadQueue().offer(path);
  }

  /**
   * The raw send: waits for the broker, and a failed send throws (ADR-0014). Call
   * {@link #sendGlassBoxEvent} or {@link #sendTrigger}, not this: the kind decides what a failure means.
   */
  private void sendPipelineEvent(String key, PipelineEventDTO event) {
    KafkaSends.await(kafkaTemplate.send(pipelineEventsTopic, key, event));
  }

  /**
   * Called after the object is deleted: a rejected object is of no use, whatever the status. False
   * when the write changed no row, and the caller then sends no event.
   */
  private boolean markRejected(FileMetadata file, UploadRejectReasonEnum reason) {
    if (fileMetadataRepository.markRejected(file.getId(), reason, file.getFileSize(),
        FileStatusEnum.TERMINAL_STATUSES) == 0) {
      log.info("File {}, but it is already terminal or deleted: no event sent", reason);
      return false;
    }
    return true;
  }

  /** A completion trigger: a failed send throws its own type, so a boundary can tell it apart (ADR-0014, 2026-10-30). */
  private void sendTrigger(String key, PipelineEventDTO event) {
    try {
      sendPipelineEvent(key, event);
    } catch (RuntimeException e) {
      throw new CompletionTriggerLostException(event.getEventType(), e);
    }
  }

  /** A glass box event: it only feeds the timeline, so a failed send is a WARN (ADR-0014, 2026-10-30). */
  private void sendGlassBoxEvent(String key, PipelineEventDTO event) {
    try {
      sendPipelineEvent(key, event);
    } catch (RuntimeException e) { // Not rethrown: the timeline loses one event; the file's work must go on.
      log.warn("Glass box event {} not sent", event.getEventType(), e);
    }
  }

  private int extractChunkNumber(String fileName) {
    Pattern pattern = Pattern.compile(".*?(\\d+)\\.(mp4|wav)");
    Matcher matcher = pattern.matcher(fileName);

    if (matcher.find()) {
      return Integer.parseInt(matcher.group(1));
    }
    return -1;
  }
}
