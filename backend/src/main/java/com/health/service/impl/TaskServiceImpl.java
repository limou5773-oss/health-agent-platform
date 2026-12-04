package com.health.service.impl;

import com.health.security.Identity;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.health.api.*;
import com.health.mapper.*;
import com.health.model.Models.*;
import com.health.model.HealthReportModels.CheckinSummary;
import com.health.model.TaskAudit;
import com.health.model.PlanTemplateModels.Template;
import com.health.service.*;
import com.health.security.AgentPermissions;
import jakarta.validation.Validator;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.*;
import org.springframework.web.client.*;

@Service
public class TaskServiceImpl implements TaskService {
  private static final Logger log = LoggerFactory.getLogger(TaskServiceImpl.class);
  private static final String CLEARED_GOAL = "源记录变更，原任务内容已清除";
  private static final String SLEEP_INVALIDATED = "源睡眠记录已变更，相关分析已失效";
  private static final String DIARY_INVALIDATED = "源日记已变更或授权已撤销，相关分析已失效";
  private static final String COMBINED_INVALIDATED = "源健康记录已变更，综合分析已失效";
  private final TaskMapper mapper;
  private final PlanMapper plans;
  private final KnowledgeService knowledge;
  private final AccountService accounts;
  private final PreferenceService preferences;
  private final NotificationService notifications;
  private final SystemSettingsService systemSettings;
  private final ObjectMapper json;
  private final Validator validator;
  private final Executor executor;
  private final TransactionTemplate tx;
  private final RestClient agent;
  private final RestClient cleanup;
  private final RestClient model;

  public TaskServiceImpl(
      TaskMapper mapper,
      PlanMapper plans,
      KnowledgeService knowledge,
      AccountService accounts,
      PreferenceService preferences,
      NotificationService notifications,
      SystemSettingsService systemSettings,
      ObjectMapper json,
      Validator validator,
      Executor taskExecutor,
      PlatformTransactionManager manager,
      @Value("${app.agent-url}") String url,
      @Value("${app.internal-service-key}") String key) {
    this.mapper = mapper;
    this.plans = plans;
    this.knowledge = knowledge;
    this.accounts = accounts;
    this.preferences = preferences;
    this.notifications = notifications;
    this.systemSettings = systemSettings;
    this.json = json;
    this.validator = validator;
    this.executor = taskExecutor;
    this.tx = new TransactionTemplate(manager);
    if (key.isBlank()) throw new IllegalArgumentException("INTERNAL_SERVICE_KEY不能为空");
    var http = java.net.http.HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    var factory = new JdkClientHttpRequestFactory(http);
    factory.setReadTimeout(Duration.ofSeconds(1200));
    var cleanupFactory = new JdkClientHttpRequestFactory(http);
    cleanupFactory.setReadTimeout(Duration.ofSeconds(10));
    var client = RestClient.builder().baseUrl(url).defaultHeader("X-Service-Key", key);
    this.agent = client.requestFactory(factory).build();
    this.cleanup = client.requestFactory(cleanupFactory).build();
    var modelFactory = new JdkClientHttpRequestFactory(http);
    modelFactory.setReadTimeout(Duration.ofSeconds(95));
    this.model = client.requestFactory(modelFactory).build();
  }

  public TaskIntent interpret(Long uid, String goal) {
    Profile profile = accounts.profile(uid);
    AgentPermissions.requireConsent(profile);
    var config = systemSettings.get();
    var today = LocalDate.now(ZoneId.of(profile.timezone));
    TaskIntent result;
    try {
      result = model.post().uri("/internal/model/task-intent")
          .body(Map.of("goal", goal, "today", today, "modelName", config.modelName(),
              "timeoutSeconds", config.modelTimeoutSeconds()))
          .retrieve().body(TaskIntent.class);
    } catch (RestClientException e) {
      throw new ApiException(502, "TASK_INTENT_UNAVAILABLE", failure(e).message());
    }
    if (result == null) throw invalidResult("未收到任务识别结果");
    accounts.identity(uid);
    if (accounts.profile(uid).aiConsentVersion != profile.aiConsentVersion)
      throw new ApiException(403, "AI_CONSENT_CHANGED", "AI授权已变化，请重新识别任务");
    return result;
  }

  @Transactional
  public Task create(Long uid, Requests.TaskCreate r) {
    Identity.requireExisting(mapper.lockUser(uid));
    Profile profile = accounts.profile(uid);
    AgentPermissions.require(profile, r.kind(), r.includeDiary());
    return queue(uid, r, profile, null);
  }

  @Transactional
  public Task followup(Long uid, String parentId, String question) {
    Identity.requireExisting(mapper.lockUser(uid));
    Task parent = owned(mapper.lock(parentId), uid);
    requireStatus(parent, "COMPLETED");
    if (parent.templateId != null) throw ApiException.conflict("此计划来自本地模板，请新建分析任务");
    Profile profile = accounts.profile(uid);
    AgentPermissions.requireCurrent(profile, parent);
    followupBackground(parent);
    String analysisKind = switch (parent.kind) {
      case "REPORT", "PLAN" -> "ANALYZE";
      case "ACTIVITY_PLAN" -> "ACTIVITY_ANALYZE";
      default -> parent.kind;
    };
    var request = new Requests.TaskCreate(question, analysisKind, parent.startDate, parent.endDate,
        parent.sourceName, null, null, parent.includeDiary,
        parent.stepSource, parent.workoutSource, parent.weightSource, parent.heartRateSource);
    return queue(uid, request, profile, parent.id);
  }

  private String followupBackground(Task parent) {
    if ("REPORT".equals(parent.kind)) {
      var report = plans.report(parent.userId, parent.reportId);
      if (report == null || report.sourceDeleted) throw ApiException.conflict("原报告已失效或删除，请新建分析任务");
      return report.content;
    }
    if (Task.isPlan(parent.kind)) {
      if (parent.planId == null) throw ApiException.conflict("原计划尚未保存");
      Requests.Draft confirmed = convert(read(parent.draftJson), Requests.Draft.class);
      var snapshot = new LinkedHashMap<String, Object>();
      snapshot.put("planId", parent.planId);
      snapshot.put("title", confirmed.title());
      snapshot.put("reason", confirmed.reason());
      snapshot.put("startDate", confirmed.startDate());
      snapshot.put("endDate", confirmed.endDate());
      snapshot.put("items", confirmed.items().stream()
          .map(item -> Map.of("date", item.date(), "time", item.time(), "title", item.title())).toList());
      return json.valueToTree(snapshot).toString();
    }
    return parent.answer;
  }

  private Task queue(Long uid, Requests.TaskCreate r, Profile profile, String parentId) {
    Task t = new Task();
    t.id = UUID.randomUUID().toString();
    t.userId = uid;
    t.parentTaskId = parentId;
    t.kind = r.kind();
    t.goal = r.goal();
    t.status = "QUEUED";
    t.startDate = r.startDate();
    t.endDate = r.endDate();
    t.planStartDate = r.planStartDate();
    t.planEndDate = r.planEndDate();
    t.sourceName = profile.aiSleep && !Task.activityOnly(t.kind) ? r.sourceName() : null;
    if (Task.usesCombinedStatistics(t.kind)) {
      t.stepSource = profile.aiActivity ? r.stepSource() : null;
      t.workoutSource = profile.aiActivity ? r.workoutSource() : null;
    }
    if ("COMBINED".equals(t.kind)) {
      t.weightSource = profile.aiWeight ? r.weightSource() : null;
      t.heartRateSource = profile.aiHeartRate ? r.heartRateSource() : null;
    }
    t.includeDiary = r.includeDiary();
    t.aiConsentVersion = profile.aiConsentVersion;
    t.taskToken = newToken();
    mapper.insert(t);
    afterCommit(() -> run(t.id, "CREATE"));
    return hydrate(mapper.get(t.id));
  }

  public List<Task> list(Long uid) {
    List<Task> result = mapper.list(uid);
    result.forEach(this::hydrate);
    return result;
  }

  @Transactional
  public Task createTemplateDraft(Long uid, Template template, Requests.Draft draft) {
    Identity.requireExisting(mapper.lockUser(uid));
    Task task = new Task();
    task.id = UUID.randomUUID().toString();
    task.userId = uid;
    task.kind = "PLAN";
    task.goal = template.title;
    task.status = "WAITING_CONFIRMATION";
    task.startDate = task.planStartDate = draft.startDate();
    task.endDate = task.planEndDate = draft.endDate();
    task.templateId = template.id;
    task.templateVersion = template.version;
    task.draftJson = json.valueToTree(draft).toString();
    task.taskToken = newToken();
    mapper.insert(task);
    return hydrate(mapper.get(task.id));
  }

  public Task get(Long uid, String id) {
    Task task = owned(mapper.get(id), uid);
    task.aiConsentRevoked = task.templateId == null
        && task.aiConsentVersion != accounts.profile(uid).aiConsentVersion;
    return hydrateDetail(task);
  }

  @Transactional
  public Task input(Long uid, String id, Requests.TaskInput r) {
    Identity.requireExisting(mapper.lockUser(uid));
    Task t = owned(mapper.lock(id), uid);
    Profile profile = accounts.profile(uid);
    AgentPermissions.requireCurrent(profile, t);
    requireStatus(t, "WAITING_INPUT");
    boolean narrowed = r.startDate() != null
        && (!r.startDate().equals(t.startDate) || !r.endDate().equals(t.endDate));
    if (narrowed) {
      if (t.parentTaskId != null) throw ApiException.conflict("追问沿用原任务的分析日期");
      if (r.startDate().isBefore(t.startDate) || r.endDate().isAfter(t.endDate))
        throw new ApiException(400, "ANALYSIS_RANGE_EXPANDED", "只能在当前范围内缩短分析日期");
      t.startDate = r.startDate();
      t.endDate = r.endDate();
    }
    boolean scopeChanged = narrowed;
    if (t.parentTaskId == null && profile.aiSleep && !Task.activityOnly(t.kind)
        && r.sourceName() != null && !r.sourceName().isBlank()) {
      scopeChanged |= !Objects.equals(t.sourceName, r.sourceName());
      t.sourceName = r.sourceName();
    }
    if (t.parentTaskId == null && Task.usesCombinedStatistics(t.kind)) {
      if (profile.aiActivity && r.stepSource() != null && !r.stepSource().isBlank()) {
        scopeChanged |= !Objects.equals(t.stepSource, r.stepSource());
        t.stepSource = r.stepSource();
      }
      if (profile.aiActivity && r.workoutSource() != null && !r.workoutSource().isBlank()) {
        scopeChanged |= !Objects.equals(t.workoutSource, r.workoutSource());
        t.workoutSource = r.workoutSource();
      }
    }
    if (t.parentTaskId == null && "COMBINED".equals(t.kind)) {
      if (profile.aiWeight && r.weightSource() != null && !r.weightSource().isBlank()) {
        scopeChanged |= !Objects.equals(t.weightSource, r.weightSource());
        t.weightSource = r.weightSource();
      }
      if (profile.aiHeartRate && r.heartRateSource() != null && !r.heartRateSource().isBlank()) {
        scopeChanged |= !Objects.equals(t.heartRateSource, r.heartRateSource());
        t.heartRateSource = r.heartRateSource();
      }
    }
    if (scopeChanged) {
      mapper.deleteSteps(t.id);
      t.statisticsJson = null;
      t.knowledgeEvidenceJson = null;
      t.answer = null;
      t.taskToken = newToken();
    }
    t.pendingInput = r.input();
    t.operationId = UUID.randomUUID().toString();
    t.status = "QUEUED";
    t.question = null;
    t.error = null;
    mapper.update(t);
    if (scopeChanged) deleteCheckpoint(t.id);
    String action = scopeChanged ? "NARROW" : "INPUT";
    afterCommit(() -> run(id, action));
    return hydrate(t);
  }

  @Transactional
  public Task draft(Long uid, String id, Requests.Draft r) {
    Task t = owned(mapper.lock(id), uid);
    requireStatus(t, "WAITING_CONFIRMATION");
    int current = read(t.draftJson).path("version").asInt();
    if (current != r.version()) throw ApiException.conflict("草稿已更新，请刷新后重试");
    ObjectNode draft = json.valueToTree(r);
    draft.put("version", current + 1);
    t.draftJson = draft.toString();
    mapper.update(t);
    return hydrateDetail(t);
  }

  @Transactional
  public Map<String, Object> confirm(Long uid, String id, Requests.Confirm r) {
    Identity.requireExisting(mapper.lockUser(uid));
    Task t = owned(mapper.lock(id), uid);
    if (t.planId != null) {
      if (!Objects.equals(t.confirmedVersion, r.version())) throw ApiException.conflict("草稿版本已失效");
      return Map.of("planId", t.planId, "taskId", id, "status", "COMPLETED");
    }
    requireStatus(t, "WAITING_CONFIRMATION");
    Requests.Draft d = convert(read(t.draftJson), Requests.Draft.class);
    if (d.version() != r.version()) throw ApiException.conflict("草稿版本已失效");
    Plan p = new Plan();
    p.userId = uid;
    p.taskId = id;
    p.title = d.title();
    p.reason = d.reason();
    p.startDate = d.startDate();
    p.endDate = d.endDate();
    plans.insert(p);
    for (Requests.DraftItem i : d.items()) {
      PlanItem item = new PlanItem();
      item.planId = p.id;
      item.date = i.date();
      item.time = i.time();
      item.title = i.title();
      item.description = i.description();
      item.reminderTime = i.reminderTime();
      plans.insertItem(item);
    }
    t.planId = p.id;
    t.confirmedVersion = d.version();
    t.confirmedAt = LocalDateTime.now();
    t.operationId = r.operationId();
    t.status = "COMPLETED";
    t.question = null;
    mapper.update(t);
    if (t.templateId == null) afterCommit(() -> closeConfirmation(id));
    return Map.of("planId", p.id, "taskId", id, "status", "COMPLETED");
  }

  @Transactional
  public Task cancel(Long uid, String id) {
    Task t = owned(mapper.lock(id), uid);
    if ("COMPLETED".equals(t.status)) throw ApiException.conflict("任务已完成");
    t.status = "CANCELLED";
    t.taskToken = newToken();
    t.question = null;
    t.draftJson = null;
    mapper.update(t);
    return hydrate(t);
  }

  @Transactional
  public Task retry(Long uid, String id) {
    Identity.requireExisting(mapper.lockUser(uid));
    Task t = owned(mapper.lock(id), uid);
    AgentPermissions.requireCurrent(accounts.profile(uid), t);
    requireStatus(t, "FAILED");
    if (!t.retryable) throw ApiException.conflict("该错误不能重试，请修正配置或参数后创建任务");
    t.status = "QUEUED";
    t.error = null;
    t.retryable = false;
    mapper.update(t);
    insertStep(id, new Requests.Step("提交手动重试", "COMPLETED", null, null));
    afterCommit(() -> run(id, "RETRY"));
    return hydrate(t);
  }

  @Transactional
  public void delete(Long uid, String id) {
    Identity.requireExisting(mapper.lockUser(uid));
    Task task = owned(mapper.lock(id), uid);
    invalidateTasks(mapper.descendants(uid, id), "前序分析已删除，追问内容已清除");
    deleteTask(task);
  }

  @Transactional
  public void deleteForAccount(Long uid, List<String> ids) {
    for (String id : ids) deleteTask(owned(mapper.lock(id), uid));
  }

  private void deleteTask(Task task) {
    String id = task.id;
    if (task.templateId == null) deleteCheckpoint(id);
    mapper.deleteSteps(id);
    mapper.detachPlans(id);
    mapper.detachReports(id);
    mapper.delete(id);
  }

  public List<Map<String, Object>> admin() {
    return mapper.admin();
  }

  @Transactional(readOnly = true)
  public TaskAudit audit(String id) {
    var metadata = mapper.audit(id);
    if (metadata == null) throw ApiException.missing();
    return new TaskAudit(metadata, mapper.auditSteps(id));
  }

  @Transactional
  public void feedback(Long uid, String id, TaskAudit.Feedback feedback) {
    Task task = owned(mapper.lock(id), uid);
    requireStatus(task, "COMPLETED");
    mapper.saveFeedback(id, feedback);
  }

  @Transactional
  public Task internalIdentity(String id, String token) {
    Task t = mapper.lock(id);
    if (t == null
        || token == null
        || !MessageDigest.isEqual(
            t.taskToken.getBytes(StandardCharsets.UTF_8), token.getBytes(StandardCharsets.UTF_8)))
      throw new ApiException(403, "INVALID_TASK_TOKEN", "任务认证无效");
    if (Set.of("CANCELLED", "FAILED").contains(t.status))
      throw new ApiException(403, "TASK_INACTIVE", "任务已终止");
    return t;
  }

  public Map<String, Object> context(Task t, Profile p) {
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("id", t.id);
    result.put("goal", t.goal);
    result.put("kind", t.kind);
    result.put("startDate", t.startDate);
    result.put("endDate", t.endDate);
    result.put("planStartDate", t.planStartDate);
    result.put("planEndDate", t.planEndDate);
    result.put("sourceName", t.sourceName);
    result.put("includeDiary", t.includeDiary);
    result.put("status", t.status);
    result.put("aiConsent", p.aiConsent);
    result.put("timezone", p.timezone);
    result.put("planId", t.planId);
    if (t.parentTaskId != null) {
      Task parent = owned(mapper.get(t.parentTaskId), t.userId);
      AgentPermissions.requireCurrent(p, parent);
      requireStatus(parent, "COMPLETED");
      result.put("previousAnalysis", Map.of("question", parent.goal, "answer", followupBackground(parent),
          "kind", parent.kind));
    }
    var runtime = systemSettings.get();
    result.put("modelName", runtime.modelName());
    result.put("modelTimeoutSeconds", runtime.modelTimeoutSeconds());
    if (Task.isPlan(t.kind) && "RUNNING".equals(t.status)) {
      result.put("savedPreferences", preferences.list(t.userId));
      if (!p.goal.isBlank()) result.put("profileGoal", p.goal);
      if (!p.preferences.isBlank()) result.put("profilePreferences", p.preferences);
      if (!p.availableTime.isEmpty()) result.put("availableTime", p.availableTime);
      if (!p.limitations.isEmpty()) result.put("limitations", p.limitations);
    }
    return result;
  }

  @Transactional
  public Long step(Task t, Requests.Step r) {
    Task current = mapper.lock(t.id);
    if (current == null
        || !"RUNNING".equals(current.status)
        || !current.taskToken.equals(t.taskToken)) {
      throw ApiException.conflict("任务已结束或状态已变化，不能写入步骤");
    }
    Long stepId = insertStep(t.id, r);
    if (current.firstStepMs == null && current.pendingInput == null)
      mapper.recordFirstStep(t.id, stepId);
    return stepId;
  }

  private Long insertStep(String taskId, Requests.Step r) {
    Step s = new Step();
    s.taskId = taskId;
    s.name = r.name();
    s.status = r.status();
    s.inputSummary = r.inputSummary();
    s.outputSummary = r.outputSummary();
    mapper.insertStep(s);
    return s.id;
  }

  @Transactional
  public CheckinSummary checkinSummary(Task t) {
    Identity.requireExisting(mapper.lockUser(t.userId));
    var completion = plans.reportCompletion(t.userId, t.startDate, t.endDate);
    step(t, new Requests.Step("get_checkin_summary", "COMPLETED", "查询任务分析周期",
        "已读取：" + t.startDate + " 至 " + t.endDate));
    return new CheckinSummary(t.startDate, t.endDate, completion.scheduled(),
        completion.completed(), completion.rate());
  }

  @Transactional
  public void invalidateCheckins(Long uid, LocalDate date) {
    invalidateTasks(mapper.affectedCheckins(uid, date), "源打卡已撤销，会话内容已清除");
  }

  @Transactional
  public void invalidate(Long uid, LocalDate date, String source, ReportSourceChange change) {
    invalidateTasks(mapper.affected(uid, date, source), SLEEP_INVALIDATED);
    mapper.invalidateReports(uid, date, source, change);
  }

  @Transactional
  public void invalidateDiary(Long uid, Set<LocalDate> dates, ReportSourceChange change) {
    invalidateTasks(mapper.affectedDiary(uid, dates), DIARY_INVALIDATED);
    mapper.invalidateDiaryReports(uid, dates, change);
  }

  @Transactional
  public void invalidateCombined(Long uid, LocalDate start, LocalDate end) {
    invalidateTasks(mapper.affectedCombined(uid, start, end, false), COMBINED_INVALIDATED);
  }

  @Transactional
  public void invalidateActivity(Long uid, LocalDate start, LocalDate end) {
    invalidateTasks(mapper.affectedCombined(uid, start, end, true), "源活动记录已变更，任务内容已清除");
  }

  private void invalidateTasks(List<Task> tasks, String reason) {
    for (Task t : tasks) {
      if ("CANCELLED".equals(t.status) && CLEARED_GOAL.equals(t.goal)) continue;
      deleteCheckpoint(t.id);
      t.goal = CLEARED_GOAL;
      t.sourceName = null;
      t.stepSource = null;
      t.workoutSource = null;
      t.weightSource = null;
      t.heartRateSource = null;
      t.answer = null;
      t.question = null;
      t.statisticsJson = null;
      t.knowledgeEvidenceJson = null;
      t.draftJson = null;
      t.pendingInput = null;
      t.feedback = null;
      t.error = reason;
      t.retryable = false;
      t.status = "CANCELLED";
      t.taskToken = newToken();
      mapper.update(t);
      mapper.deleteSteps(t.id);
    }
  }

  @Transactional
  public void recoverInterrupted() {
    String reason = "Java服务重启中断任务，请手动重试";
    mapper.recordInterruptedSteps(reason);
    mapper.recoverInterrupted(reason);
  }

  private void run(String id, String action) {
    Task t = null;
    long startedAt = 0;
    try {
      t =
          tx.execute(
              status -> {
                Task task = mapper.lock(id);
                if (task == null || !"QUEUED".equals(task.status)) return null;
                accounts.identity(task.userId);
                AgentPermissions.requireCurrent(accounts.profile(task.userId), task);
                task.status = "RUNNING";
                mapper.update(task);
                return task;
              });
      if (t == null) return;
      startedAt = System.nanoTime();
      Map<String, Object> body = new LinkedHashMap<>();
      body.put("taskToken", t.taskToken);
      JsonNode result;
      if ("CREATE".equals(action)) {
        body.put("taskId", t.id);
        body.put("goal", t.goal);
        body.put("kind", t.kind);
        body.put("startDate", t.startDate);
        body.put("endDate", t.endDate);
        body.put("planStartDate", t.planStartDate);
        body.put("planEndDate", t.planEndDate);
        body.put("sourceName", t.sourceName);
        body.put("includeDiary", t.includeDiary);
        result = agent.post().uri("/internal/runs").body(body).retrieve().body(JsonNode.class);
      } else {
        body.put("action", action);
        if (t.pendingInput != null) {
          body.put("input", t.pendingInput);
          body.put("inputId", t.operationId);
        }
        result =
            agent
                .post()
                .uri("/internal/runs/{id}/resume", id)
                .body(body)
                .retrieve()
                .body(JsonNode.class);
      }
      final Task started = t;
      long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
      tx.executeWithoutResult(status -> {
        applyResult(started, result);
        mapper.addDuration(id, elapsedMs);
      });
    } catch (Exception e) {
      final Task started = t;
      long elapsedMs = started == null ? 0 : TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
      log.warn("Agent task {} failed ({})", id, e.getClass().getSimpleName());
      tx.executeWithoutResult(
          status -> {
            if (started != null) mapper.addDuration(id, elapsedMs);
            Task current = mapper.lock(id);
            if (current == null || !Set.of("QUEUED", "RUNNING").contains(current.status)) return;
            if (started != null && !current.taskToken.equals(started.taskToken)) return;
            current.status = "FAILED";
            RunFailure failure = failure(e);
            current.retryable = failure.retryable();
            current.error = failure.message();
            mapper.update(current);
            insertStep(id, new Requests.Step("任务执行失败", "FAILED", null, failure.message()));
          });
    }
  }

  private void applyResult(Task started, JsonNode result) {
    mapper.lockUser(started.userId);
    Task t = mapper.lock(started.id);
    if (t == null || !"RUNNING".equals(t.status) || !t.taskToken.equals(started.taskToken)) return;
    accounts.identity(t.userId);
    AgentPermissions.requireCurrent(accounts.profile(t.userId), t);
    if (result == null || !result.isObject()) throw invalidResult("Python未返回结构化结果");
    String status = result.path("status").asText();
    if (!Set.of("COMPLETED", "WAITING_INPUT", "WAITING_CONFIRMATION").contains(status))
      throw invalidResult("任务结果状态无效");
    t.status = status;
    t.answer = text(result, "answer");
    t.question = text(result, "question");
    t.statisticsJson = result.hasNonNull("statistics") ? result.get("statistics").toString() : null;
    t.knowledgeEvidenceJson = result.hasNonNull("knowledgeEvidence") ? result.get("knowledgeEvidence").toString() : null;
    if ("WAITING_INPUT".equals(status) && (t.question == null || t.question.isBlank()))
      throw invalidResult("待补充任务缺少问题");
    if ("WAITING_CONFIRMATION".equals(status)) {
      if (!Task.isPlan(t.kind) || !result.path("draft").isObject())
        throw invalidResult("待确认任务缺少计划草稿");
      ObjectNode node = (ObjectNode) result.get("draft");
      node.put("version", 1);
      Requests.Draft d = convert(node, Requests.Draft.class);
      if (!validator.validate(d).isEmpty()
          || !d.startDate().equals(t.planStartDate)
          || !d.endDate().equals(t.planEndDate)) throw invalidResult("模型草稿未符合计划周期或字段约束");
      t.draftJson = node.toString();
    }
    if ("COMPLETED".equals(status)) {
      if (Task.isPlan(t.kind)) throw invalidResult("计划必须经用户确认");
      if ("REPORT".equals(t.kind)) {
        JsonNode node = result.path("report");
        String title = text(node, "title"), content = text(node, "content");
        if (title == null
            || title.isBlank()
            || title.length() > 200
            || content == null
            || content.isBlank()
            || !node.path("references").isArray()) throw invalidResult("报告结果字段无效");
        Report report = new Report();
        report.userId = t.userId;
        report.taskId = t.id;
        report.title = title;
        report.content = content;
        report.startDate = t.startDate;
        report.endDate = t.endDate;
        report.reportVersion = plans.nextReportVersion(t.userId, report.reportType, t.startDate, t.endDate);
        report.sourceName = t.sourceName;
        report.includeDiary = t.includeDiary;
        if (!(result.get("statistics") instanceof ObjectNode statistics))
          throw invalidResult("报告缺少睡眠统计");
        var completion = plans.reportCompletion(t.userId, t.startDate, t.endDate);
        ObjectNode snapshot = statistics.deepCopy();
        snapshot.set("completion", json.valueToTree(completion));
        snapshot.set("completionRate", json.valueToTree(completion.rate()));
        report.statisticsJson = snapshot.toString();
        report.referencesJson = node.get("references").toString();
        plans.insertReport(report);
        notifications.reportReady(t.userId, report.id);
        t.reportId = report.id;
      } else if (t.answer == null || t.answer.isBlank()) throw invalidResult("分析结果为空");
    }
    t.pendingInput = null;
    t.operationId = null;
    t.error = null;
    t.retryable = false;
    mapper.update(t);
  }

  private void closeConfirmation(String id) {
    Task t = mapper.get(id);
    if (t == null || !"COMPLETED".equals(t.status)) return;
    try {
      AgentPermissions.requireCurrent(accounts.profile(t.userId), t);
      agent
          .post()
          .uri("/internal/runs/{id}/resume", id)
          .body(Map.of("taskToken", t.taskToken, "action", "CONFIRM", "planId", t.planId))
          .retrieve()
          .toBodilessEntity();
    } catch (Exception e) {
      log.warn(
          "Plan saved, checkpoint closure failed for {} ({})", id, e.getClass().getSimpleName());
      tx.executeWithoutResult(
          status -> {
            Task current = mapper.lock(id);
            if (current != null && "COMPLETED".equals(current.status)) {
              current.error = "计划已保存，Python检查点闭合失败：" + failure(e).message();
              mapper.update(current);
            }
          });
    }
  }

  private void deleteCheckpoint(String id) {
    try {
      cleanup.delete().uri("/internal/runs/{id}", id).retrieve().toBodilessEntity();
    } catch (RestClientException e) {
      throw new ApiException(502, "CHECKPOINT_DELETE_FAILED", "Python检查点删除失败，请恢复分析服务后重试");
    }
  }

  private Task hydrate(Task t) {
    t.statistics = read(t.statisticsJson);
    t.draft = read(t.draftJson);
    t.steps = mapper.steps(t.id);
    return t;
  }

  private Task hydrateDetail(Task t) {
    hydrate(t);
    t.knowledgeEvidence = read(t.knowledgeEvidenceJson);
    if (t.knowledgeEvidence != null)
      t.publishedReferenceIds = knowledge.publishedReferenceIds(t.knowledgeEvidence.path("references"));
    return t;
  }

  private JsonNode read(String value) {
    if (value == null) return null;
    try {
      return json.readTree(value);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("已保存JSON无效", e);
    }
  }

  private <T> T convert(JsonNode value, Class<T> type) {
    try {
      return json.treeToValue(value, type);
    } catch (JsonProcessingException e) {
      throw invalidResult("Python返回字段格式无效");
    }
  }

  private static String text(JsonNode node, String key) {
    return node.hasNonNull(key) ? node.get(key).asText() : null;
  }

  private static Task owned(Task t, Long uid) {
    if (t == null || !t.userId.equals(uid)) throw ApiException.missing();
    return t;
  }

  private static void requireStatus(Task t, String status) {
    if (!status.equals(t.status)) throw ApiException.conflict("当前任务状态不允许此操作");
  }

  private void afterCommit(Runnable action) {
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCommit() {
            executor.execute(action);
          }
        });
  }

  private static String newToken() {
    byte[] bytes = new byte[32];
    new SecureRandom().nextBytes(bytes);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  private static ApiException invalidResult(String message) {
    return new ApiException(502, "INVALID_AGENT_RESULT", message);
  }

  private record RunFailure(String message, boolean retryable) {}

  private RunFailure failure(Exception e) {
    if (e instanceof ApiException a) return new RunFailure(a.code + "：" + a.getMessage(), false);
    if (e instanceof RestClientResponseException h) {
      int status = h.getStatusCode().value();
      boolean transientStatus = status == 408 || status == 429 || status == 502 || status == 503 || status == 504;
      var malformed = new RunFailure("Python返回非规范错误响应 HTTP " + status, transientStatus);
      try {
        JsonNode body = json.readTree(h.getResponseBodyAsString());
        if (body == null || !body.path("code").isTextual() || !body.path("message").isTextual())
          return malformed;
        String code = body.get("code").asText();
        String message = body.get("message").asText();
        if (!code.matches("[A-Z0-9_]{1,80}") || message.isBlank()) return malformed;
        String summary = "Python HTTP " + status + " " + code + "：" + message;
        boolean retryable = switch (code) {
          case "JAVA_TIMEOUT", "JAVA_CONNECTION_FAILED", "JAVA_UNAVAILABLE",
              "MODEL_TIMEOUT", "MODEL_CONNECTION_FAILED", "MODEL_RATE_LIMITED", "MODEL_UNAVAILABLE" -> true;
          default -> false;
        };
        return new RunFailure(summary.length() > 850 ? summary.substring(0, 850) : summary,
            transientStatus && retryable);
      } catch (JsonProcessingException invalidJson) {
        return malformed;
      }
    }
    if (e instanceof ResourceAccessException) return new RunFailure("Python服务连接或请求超时", true);
    return new RunFailure("任务执行失败：" + e.getClass().getSimpleName(), false);
  }
}
