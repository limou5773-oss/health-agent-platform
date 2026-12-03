package com.health.model;

import java.time.LocalDate;
import java.time.LocalDateTime;

public final class TriggerModels {
  private TriggerModels() {}

  public enum Kind { WEEKLY_REVIEW, SLEEP_IMPORT, MONTHLY_REVIEW }
  public enum ImportTaskKind { ANALYZE, COMBINED }

  public record Settings(boolean weeklyEnabled, boolean monthlyEnabled, boolean importEnabled,
      int importDays, String sourceName, boolean notifyInApp, ImportTaskKind importTaskKind) {}

  public record Run(Kind kind, String eventKey, LocalDate startDate, LocalDate endDate,
      String sourceName, LocalDateTime createdAt, String taskId, String taskStatus, Long reportId, String taskKind) {}
}
