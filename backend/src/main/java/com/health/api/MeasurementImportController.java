package com.health.api;

import com.health.model.MeasurementImportModels.*;
import com.health.security.Identity;
import com.health.service.MeasurementImportService;
import com.health.service.ImportAdminService;
import com.health.service.NotificationService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.Pattern;
import java.util.List;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/{module:weight|heart-rate}/imports")
public class MeasurementImportController {
  private final MeasurementImportService service;
  private final ImportAdminService importAdmin;
  private final NotificationService notifications;

  public MeasurementImportController(MeasurementImportService service, ImportAdminService importAdmin,
      NotificationService notifications) {
    this.service = service;
    this.importAdmin = importAdmin;
    this.notifications = notifications;
  }

  @PostMapping(value = "/preview", consumes = "multipart/form-data")
  public Preview upload(HttpServletRequest request, @PathVariable String module, @RequestPart MultipartFile file,
      @RequestParam(defaultValue = "CSV") Format format,
      @RequestParam(required = false) @Pattern(regexp = "[0-9]{1,32}") String miFitnessSid) {
    Long userId = Identity.user(request).id;
    Metric metric = metric(module);
    try {
      return switch (format) {
        case CSV -> service.preview(userId, metric, file);
        case APPLE_HEALTH -> service.previewApple(userId, metric, file);
        case MI_FITNESS -> service.previewMiFitness(userId, metric, file, miFitnessSid);
      };
    } catch (ApiException e) {
      if (e.status == 400 || "MEASUREMENT_CONFLICT".equals(e.code)) {
        importAdmin.rejected(metric.importKind, userId, format.name(), e.code);
        notifications.importRejected(userId, metric.importKind);
      }
      throw e;
    }
  }

  public enum Format { CSV, APPLE_HEALTH, MI_FITNESS }

  @GetMapping("/{id}")
  public Preview preview(HttpServletRequest request, @PathVariable String module, @PathVariable Long id) {
    return service.preview(Identity.user(request).id, metric(module), id);
  }

  @PostMapping("/{id}/confirm")
  public Batch confirm(HttpServletRequest request, @PathVariable String module, @PathVariable Long id) {
    Metric metric = metric(module);
    Long userId = Identity.user(request).id;
    try {
      return service.confirm(userId, metric, id);
    } catch (ApiException e) {
      if ("MEASUREMENT_CONFLICT".equals(e.code)) {
        importAdmin.recordIssue(metric.importKind, userId, id, e.code);
        notifications.importConflict(userId, id, metric.importKind);
      }
      throw e;
    }
  }

  @GetMapping
  public List<Batch> history(HttpServletRequest request, @PathVariable String module) {
    return service.history(Identity.user(request).id, metric(module));
  }

  private static Metric metric(String module) {
    return module.equals("weight") ? Metric.WEIGHT : Metric.HEART_RATE;
  }
}
