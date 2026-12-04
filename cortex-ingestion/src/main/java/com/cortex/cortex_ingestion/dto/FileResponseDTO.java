package com.cortex.cortex_ingestion.dto;

import java.time.Instant;
import java.util.UUID;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class FileResponseDTO {
  private UUID fileId;
  private String fileDisplayName;
  private String objectName;
  private String contentType;
  private Long fileSize;
  private Double durationSeconds;
  private String fileStatus;
  private String rejectionReason;
  private String playbackStatus;
  // When the upload was started (the row's creation). An Instant, so the browser shows it in its own zone.
  private Instant createdAt;
}
