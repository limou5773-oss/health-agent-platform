from datetime import date, datetime, time
from typing import Annotated, Literal, Self

from pydantic import BaseModel, ConfigDict, Field, model_validator


TaskId = Annotated[str, Field(pattern=r"^[A-Za-z0-9_-]{1,64}$")]
CreatableTaskKind = Literal["ANALYZE", "PLAN", "REPORT", "COMBINED", "ACTIVITY_PLAN"]
TaskKind = CreatableTaskKind | Literal["ACTIVITY_ANALYZE"]
ResultStatus = Literal["COMPLETED", "WAITING_INPUT", "WAITING_CONFIRMATION"]


class RequestModel(BaseModel):
    model_config = ConfigDict(extra="forbid")


class TaskIntent(RequestModel):
    kind: CreatableTaskKind | None = None
    startDate: date | None = None
    endDate: date | None = None
    planStartDate: date | None = None
    planEndDate: date | None = None
    question: str | None = Field(default=None, max_length=500)

    @model_validator(mode="after")
    def ranges(self) -> Self:
        if self.startDate and self.endDate and not 0 <= (self.endDate - self.startDate).days < 366:
            raise ValueError("分析日期范围必须为1至366天")
        if self.planStartDate and self.planEndDate and not 0 <= (self.planEndDate - self.planStartDate).days < 31:
            raise ValueError("计划日期范围必须为1至31天")
        return self


class TaskSpec(BaseModel):
    goal: str = Field(min_length=1, max_length=2000)
    kind: TaskKind
    startDate: date
    endDate: date
    sourceName: str | None = Field(default=None, max_length=100)
    includeDiary: bool = False
    planStartDate: date | None = None
    planEndDate: date | None = None

    @model_validator(mode="after")
    def date_ranges(self) -> Self:
        if not 0 <= (self.endDate - self.startDate).days < 366:
            raise ValueError("统计日期范围必须为1至366天")
        if self.kind in ("PLAN", "ACTIVITY_PLAN"):
            if self.planStartDate is None or self.planEndDate is None:
                raise ValueError("计划任务必须显式提供planStartDate和planEndDate")
            if not 0 <= (self.planEndDate - self.planStartDate).days < 31:
                raise ValueError("计划日期范围必须为1至31天")
        return self


class RunRequest(TaskSpec, RequestModel):
    taskId: TaskId
    taskToken: str = Field(min_length=1, repr=False)


class ResumeRequest(RequestModel):
    taskToken: str = Field(min_length=1, repr=False)
    action: Literal["INPUT", "NARROW", "CONFIRM", "RETRY"]
    input: str | None = Field(default=None, min_length=1, max_length=4000)
    inputId: str | None = Field(default=None, min_length=1, max_length=100)
    planId: int | None = Field(default=None, gt=0)

    @model_validator(mode="after")
    def action_payload(self) -> Self:
        if self.action in ("INPUT", "NARROW") and self.input is None:
            raise ValueError("补充请求必须提供input")
        if self.action == "NARROW" and self.inputId is None:
            raise ValueError("缩短分析日期必须提供inputId")
        if self.inputId is not None and self.input is None:
            raise ValueError("inputId必须与input同时提供")
        if self.action == "CONFIRM" and self.planId is None:
            raise ValueError("CONFIRM必须提供已保存的planId")
        return self


class SavedPreference(BaseModel):
    kind: Literal["GOAL", "EXERCISE", "ROUTINE", "REMINDER"]
    content: str = Field(min_length=1, max_length=500)


class PreviousAnalysis(BaseModel):
    question: str
    answer: str
    kind: TaskKind | None = None


class TaskContext(TaskSpec):
    id: str | int
    status: str
    aiConsent: bool
    timezone: str
    planId: int | None = None
    savedPreferences: list[SavedPreference] = Field(default_factory=list)
    profileGoal: str | None = None
    profilePreferences: str | None = None
    availableTime: str | None = None
    limitations: str | None = None
    previousAnalysis: PreviousAnalysis | None = None
    modelName: str = ""
    modelTimeoutSeconds: int = Field(default=90, ge=5, le=90)


class SleepRecordEvidence(BaseModel):
    id: int
    startTime: str
    endTime: str
    sleepDate: date
    durationMinutes: float
    sourceName: str
    corrected: bool


class SleepRecordPage(BaseModel):
    totalCount: int
    records: list[SleepRecordEvidence]


class DailySleep(BaseModel):
    date: date
    hours: float | None
    recordCount: int
    firstStartTime: str | None = None
    lastEndTime: str | None = None


class ScheduleVariation(BaseModel):
    comparedDays: int
    averageStartChangeMinutes: float
    averageEndChangeMinutes: float


class SleepStatistics(BaseModel):
    startDate: date
    endDate: date
    sourceName: str | None
    sources: list[str] | None = None
    periodDays: int
    validDays: int
    coverageRate: float
    averageHours: float | None
    totalHours: float
    recordCount: int
    dataCutoff: str | None
    scheduleVariation: ScheduleVariation | None = None
    daily: list[DailySleep]


class CombinedDay(BaseModel):
    date: date
    value: int | float | None


class WorkoutRepetitions(BaseModel):
    exerciseType: str
    totalRepetitions: int
    recordedSessions: int


class CombinedMetric(BaseModel):
    key: Literal["SLEEP", "STEPS", "WORKOUT", "WEIGHT", "HEART_RATE"]
    unit: str
    basis: str
    validDays: int | None
    recordCount: int | None
    sources: list[str]
    daily: list[CombinedDay]
    issue: str | None
    repetitionsByType: list[WorkoutRepetitions] = Field(default_factory=list)


class CombinedStatistics(BaseModel):
    startDate: date
    endDate: date
    periodDays: int
    metrics: list[CombinedMetric]
    diaryIds: list[int] = Field(default_factory=list)


class DiaryEntry(RequestModel):
    id: int = Field(gt=0)
    recordedAt: datetime
    mood: str = Field(max_length=40)
    stressLevel: Annotated[int, Field(strict=True, ge=0, le=10)] | None
    bodyFeeling: str = Field(max_length=500)
    events: str = Field(max_length=1000)
    tags: str = Field(max_length=200)
    note: str = Field(max_length=2000)
    sourceName: str = Field(min_length=1, max_length=100)


class DiaryContext(RequestModel):
    startDate: date
    endDate: date
    limit: Literal[20]
    totalCount: int = Field(ge=0)
    returnedCount: int = Field(ge=0, le=20)
    truncated: bool
    entries: list[DiaryEntry] = Field(max_length=20)


class PlanMetadata(BaseModel):
    id: int
    startDate: date
    endDate: date
    status: str


class CheckinSummary(BaseModel):
    startDate: date
    endDate: date
    scheduled: int
    completed: int
    completionRate: float | None


class DraftItem(RequestModel):
    date: date
    time: Annotated[str, Field(pattern=r"^(?:[01]\d|2[0-3]):[0-5]\d$")]
    reminderTime: Annotated[str, Field(pattern=r"^(?:[01]\d|2[0-3]):[0-5]\d$")] | None = None
    title: str = Field(min_length=1, max_length=200)
    description: str = Field(
        min_length=1,
        max_length=2000,
        description="说明任务的具体做法，以及用户可自行核对的完成条件。",
    )


class PlanDraft(RequestModel):
    title: str = Field(min_length=1, max_length=200)
    reason: str = Field(min_length=1, max_length=4000)
    startDate: date
    endDate: date
    items: list[DraftItem] = Field(min_length=1, max_length=93)

    @model_validator(mode="after")
    def item_dates(self) -> Self:
        if not 0 <= (self.endDate - self.startDate).days < 31:
            raise ValueError("计划草稿日期范围必须为1至31天")
        if any(not self.startDate <= item.date <= self.endDate for item in self.items):
            raise ValueError("计划项目必须位于草稿日期范围内")
        return self


class ArticleReference(BaseModel):
    id: int
    title: str
    sourceName: str
    sourceUrl: str | None
    updatedAt: str | None = None


class Article(ArticleReference):
    content: str
    updatedAt: str
    published: bool


class KnowledgeEvidence(BaseModel):
    matchedCount: int
    references: list[ArticleReference]


class ModelReport(RequestModel):
    title: str = Field(min_length=1, max_length=200)
    content: str = Field(min_length=1, max_length=20000)
    referenceIds: list[int] = Field(max_length=30)


class ModelDecision(RequestModel):
    """Only model-authored text; statistics and source metadata come from real tools."""

    status: ResultStatus
    answer: str | None = Field(default=None, min_length=1, max_length=20000)
    question: str | None = Field(default=None, min_length=1, max_length=2000)
    draft: PlanDraft | None = None
    report: ModelReport | None = None
    referenceIds: list[int] = Field(default_factory=list, max_length=30)

    @model_validator(mode="after")
    def result_shape(self) -> Self:
        if self.status == "WAITING_INPUT":
            if self.question is None or self.draft is not None or self.report is not None:
                raise ValueError("待补充时必须提供问题，不能生成计划或报告")
        elif self.status == "WAITING_CONFIRMATION":
            if self.draft is None or self.question is not None or self.report is not None:
                raise ValueError("待确认时必须提供计划草稿")
        elif self.answer is None or self.question is not None or self.draft is not None:
            raise ValueError("完成时必须提供回答且不能包含待处理问题或草稿")
        return self


class AgentReport(BaseModel):
    title: str
    content: str
    references: list[ArticleReference]


class AgentResult(BaseModel):
    status: ResultStatus
    answer: str | None = None
    question: str | None = None
    statistics: SleepStatistics | CombinedStatistics | None = None
    draft: PlanDraft | None = None
    report: AgentReport | None = None
    knowledgeEvidence: KnowledgeEvidence | None = None


class EmptyArguments(RequestModel):
    pass


class RevisionItem(RequestModel):
    id: int | None = Field(gt=0)
    date: date
    time: time
    title: str = Field(min_length=1, max_length=200)
    description: str = Field(max_length=2000)
    reminderTime: time | None


class RevisionContent(RequestModel):
    title: str = Field(min_length=1, max_length=200)
    reason: str = Field(min_length=1, max_length=4000)
    startDate: date
    endDate: date
    items: list[RevisionItem] = Field(min_length=1, max_length=93)


class ReviewPeriod(RequestModel):
    startDate: date
    endDate: date
    periodDays: int
    validDays: int
    requiredDays: int
    coverageRate: float
    sufficient: bool
    average: float | None
    missingDates: list[date]
    recordCount: int | None


class ReviewComparison(RequestModel):
    metric: Literal["SLEEP", "STEPS", "WORKOUT", "WEIGHT", "HEART_RATE"]
    sourceName: str | None
    recent: ReviewPeriod
    historical: ReviewPeriod
    difference: float | None


class PlanReviewEvidence(RequestModel):
    scheduled: int
    completed: int
    completionRate: float | None
    comparison: ReviewComparison


class RevisionSuggestion(RequestModel):
    note: str = Field(min_length=1, max_length=1000)
    content: RevisionContent


class KnowledgeArguments(RequestModel):
    query: str = Field(min_length=1, max_length=200)


class MealPhotoCandidate(RequestModel):
    foodName: str = Field(min_length=1, max_length=100)
    portionGrams: int | None = Field(ge=1, le=10000)
    confidence: Literal["LOW", "MEDIUM", "HIGH"]


class MealPhotoPreview(RequestModel):
    candidates: list[MealPhotoCandidate] = Field(max_length=8)


class CheckupItem(RequestModel):
    name: str = Field(min_length=1, max_length=120)
    value: str = Field(min_length=1, max_length=80)
    unit: str = Field(max_length=50)
    referenceRange: str = Field(max_length=200)
    location: str = Field(min_length=1, max_length=180)
    excerpt: str = Field(min_length=1, max_length=400)
    pageNumber: int | None = Field(default=None, ge=1, le=5)


class CheckupPreview(RequestModel):
    reportDate: date | None
    items: list[CheckupItem] = Field(max_length=50)


class PagedCheckupPreview(CheckupPreview):
    pageCount: int
