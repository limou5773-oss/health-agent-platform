<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from "vue";
import { RefreshCw, Trash2 } from "@lucide/vue";
import { api, errorMessage, json, kindText, statusText } from "../api";
import type { TaskDetail } from "../types";
import StateNotice from "./StateNotice.vue";
import DraftEditor from "./DraftEditor.vue";
import SleepSummary from "./SleepSummary.vue";
import CombinedAnalysisSummary from "./CombinedAnalysisSummary.vue";
import KnowledgeReferences from "./KnowledgeReferences.vue";
import { reportMetrics } from "../report-metrics";
const props = defineProps<{ id: string; sources: string[] }>();
const emit = defineEmits<{ changed: []; deleted: []; followedUp: [id: string] }>();
const task = ref<TaskDetail | null>(null),
  loading = ref(true),
  error = ref(""),
  actionError = ref(""),
  busy = ref(false),
  input = ref(""),
  sourceName = ref("");
const sourceFields = {
  SLEEP: "sourceName", STEPS: "stepSource", WORKOUT: "workoutSource",
  WEIGHT: "weightSource", HEART_RATE: "heartRateSource",
} as const;
const selectedSources = ref<Partial<Record<keyof typeof sourceFields, string>>>({});
const conflicts = computed(() => {
  const current = task.value;
  if (current?.status !== "WAITING_INPUT" || current.aiConsentRevoked || current.parentTaskId ||
      !current.statistics || !("metrics" in current.statistics)) return [];
  return current.statistics.metrics.filter(metric => metric.issue && metric.sources.length);
});
const sourceChanges = computed(() => Object.fromEntries(conflicts.value
  .filter(({ key }) => selectedSources.value[key])
  .map(({ key }) => [sourceFields[key], selectedSources.value[key]])));
const hasSourceChanges = computed(() =>
  (!!sourceName.value && sourceName.value !== task.value?.sourceName) ||
  Object.keys(sourceChanges.value).length > 0,
);
const dateRange = ref<{ startDate: string; endDate: string } | null>(null);
const hasNarrowerRange = computed(() => {
  const range = dateRange.value;
  const current = task.value;
  return !!range?.startDate && !!range.endDate && !!current &&
    (range.startDate !== current.startDate || range.endDate !== current.endDate);
});
let timer: number | undefined;
let active = true;
const feedbackBusy = ref(false);
const feedbackError = ref("");
const followupQuestion = ref("");
const isActivityOnly = computed(() => task.value?.kind === "ACTIVITY_PLAN" || task.value?.kind === "ACTIVITY_ANALYZE");
async function askFollowup() {
  busy.value = true;
  actionError.value = "";
  try {
    const next = await api<TaskDetail>(`/agent/tasks/${encodeURIComponent(props.id)}/followups`,
      json("POST", { question: followupQuestion.value }));
    emit("followedUp", next.id);
  } catch (cause) {
    actionError.value = errorMessage(cause);
  } finally {
    busy.value = false;
  }
}
async function saveFeedback(feedback: NonNullable<TaskDetail["feedback"]>) {
  feedbackBusy.value = true;
  feedbackError.value = "";
  try {
    await api(`/agent/tasks/${encodeURIComponent(props.id)}/feedback`, json("PUT", { feedback }));
    if (task.value) task.value.feedback = feedback;
  } catch (cause) {
    feedbackError.value = errorMessage(cause);
  } finally {
    feedbackBusy.value = false;
  }
}
async function load(initial = false) {
  window.clearTimeout(timer);
  error.value = "";
  if (initial) loading.value = true;
  try {
    const next = await api<TaskDetail>(
      `/agent/tasks/${encodeURIComponent(props.id)}`,
    );
    if (!active) return;
    const previousStatus = task.value?.status;
    task.value = next;
    if (previousStatus && previousStatus !== next.status) emit("changed");
    if (["QUEUED", "RUNNING"].includes(next.status))
      timer = window.setTimeout(() => {
        void load();
      }, 2500);
  } catch (cause) {
    if (active) error.value = errorMessage(cause);
  } finally {
    loading.value = false;
  }
}
async function action(name: "input" | "retry" | "cancel") {
  busy.value = true;
  actionError.value = "";
  window.clearTimeout(timer);
  try {
    task.value = await api<TaskDetail>(
      `/agent/tasks/${encodeURIComponent(props.id)}/${name}`,
      json(
        "POST",
        name === "input"
          ? {
              input: (hasSourceChanges.value || hasNarrowerRange.value) && !input.value.trim()
                ? "请按本次选择的范围和来源重新查询并继续。"
                : input.value,
              ...(sourceName.value ? { sourceName: sourceName.value } : {}),
              ...sourceChanges.value,
              ...(hasNarrowerRange.value ? dateRange.value : {}),
            }
          : undefined,
      ),
    );
    input.value = "";
    sourceName.value = "";
    selectedSources.value = {};
    dateRange.value = null;
    emit("changed");
    await load();
  } catch (cause) {
    actionError.value = errorMessage(cause);
  } finally {
    busy.value = false;
  }
}
async function remove() {
  if (!window.confirm("删除此任务及其会话记录？以它为前序的追问内容也会清除。")) return;
  busy.value = true;
  actionError.value = "";
  window.clearTimeout(timer);
  try {
    await api(`/agent/tasks/${encodeURIComponent(props.id)}`, json("DELETE"));
    emit("deleted");
  } catch (cause) {
    actionError.value = errorMessage(cause);
  } finally {
    busy.value = false;
  }
}
function update(next: TaskDetail) {
  task.value = next;
  emit("changed");
}
function confirmed(planId: number) {
  if (task.value) {
    task.value.status = "COMPLETED";
    task.value.planId = planId;
  }
  emit("changed");
}
onMounted(() => {
  void load(true);
});
onUnmounted(() => {
  active = false;
  window.clearTimeout(timer);
});
</script>
<template>
  <section class="panel task-detail">
    <div class="section-heading">
      <h2>任务 #{{ id }}</h2>
      <div class="actions">
        <button
          class="icon-button"
          :disabled="loading || busy"
          aria-label="刷新任务"
          @click="load(true)"
        >
          <RefreshCw :size="17" /></button
        ><button
          class="icon-button danger-text"
          :disabled="busy"
          aria-label="删除任务"
          @click="remove"
        >
          <Trash2 :size="17" />
        </button>
      </div>
    </div>
    <StateNotice :loading="loading" :error="error" @retry="load(true)" />
    <p v-if="actionError" class="feedback error" role="alert">
      {{ actionError }}
    </p>
    <template v-if="task && !loading && !error"
      ><div class="task-topline">
        <span
          class="tag"
          :class="{
            danger: task.status === 'FAILED',
            warm: task.status.startsWith('WAITING'),
          }"
          >{{ statusText[task.status] }}</span
        ><span class="small muted"
          >{{ kindText[task.kind] }} ·
          {{ task.createdAt.replace("T", " ") }}</span
        >
      </div>
      <h3 class="task-goal">{{ task.goal }}</h3>
      <RouterLink v-if="task.parentTaskId && task.status !== 'CANCELLED'" class="text-link"
        :to="{ path: '/agent', query: { task: task.parentTaskId } }">查看前一轮任务</RouterLink>
      <div v-if="task.status === 'COMPLETED'" class="actions">
        <span>结果反馈</span>
        <button class="secondary" :disabled="feedbackBusy" :aria-pressed="task.feedback === 'HELPFUL'"
          @click="saveFeedback('HELPFUL')">有帮助</button>
        <button class="secondary" :disabled="feedbackBusy" :aria-pressed="task.feedback === 'NOT_HELPFUL'"
          @click="saveFeedback('NOT_HELPFUL')">没有帮助</button>
        <span v-if="task.feedback" class="small muted" role="status">
          已反馈{{ task.feedback === "HELPFUL" ? "有帮助" : "没有帮助" }}
        </span>
      </div>
      <p v-if="feedbackError" class="feedback error" role="alert">{{ feedbackError }}</p>
      <dl class="meta-list">
        <div v-if="task.templateId">
          <dt>草稿来源</dt>
          <dd>计划模板 #{{ task.templateId }} · 第 {{ task.templateVersion }} 版</dd>
        </div>
        <div v-else>
          <dt>分析数据</dt>
          <dd>{{ task.startDate }} 至 {{ task.endDate }}</dd>
        </div>
        <div v-if="task.kind === 'PLAN' || task.kind === 'ACTIVITY_PLAN'">
          <dt>计划周期</dt>
          <dd>{{ task.planStartDate }} 至 {{ task.planEndDate }}</dd>
        </div>
        <div v-if="!task.templateId && !isActivityOnly">
          <dt>睡眠来源</dt>
          <dd>{{ task.sourceName || "未指定；多来源冲突时需要补充" }}</dd>
        </div>
        <template v-if="task.kind === 'COMBINED' || isActivityOnly">
          <div v-if="task.stepSource"><dt>步数来源</dt><dd>{{ task.stepSource }}</dd></div>
          <div v-if="task.workoutSource"><dt>运动来源</dt><dd>{{ task.workoutSource }}</dd></div>
          <div v-if="task.weightSource"><dt>体重来源</dt><dd>{{ task.weightSource }}</dd></div>
          <div v-if="task.heartRateSource"><dt>心率来源</dt><dd>{{ task.heartRateSource }}</dd></div>
        </template>
        <div v-if="!task.templateId">
          <dt>日记背景</dt>
          <dd>
            <span class="tag" :class="{ warm: !task.includeDiary }">{{
              task.includeDiary ? "已启用授权日记" : "未启用日记"
            }}</span>
          </dd>
        </div>
        <div v-if="!task.templateId">
          <dt>首步反馈</dt>
          <dd>{{ task.firstStepMs === null ? "暂无采样" : `${task.firstStepMs} 毫秒` }}</dd>
        </div>
        <div v-if="!task.templateId">
          <dt>累计执行耗时</dt>
          <dd>{{ task.durationMs === null ? "暂无采样" : `${task.durationMs} 毫秒` }}</dd>
        </div>
      </dl>
      <p v-if="task.includeDiary" class="footnote">
        本次允许读取分析日期内逐条授权的日记，最多最近 20
        条，独立于睡眠来源。是否实际读取及使用范围以执行过程和结果说明为准；日记是个人自述，不是诊断依据。相关授权或内容变更会使任务及报告失效。
      </p>
      <p
        v-if="['QUEUED', 'RUNNING'].includes(task.status)"
        class="feedback"
        role="status"
      >
        <span class="loading-dot"></span>任务正在处理，状态每 2.5 秒更新。
      </p>
      <p v-if="task.aiConsentRevoked" class="feedback" role="status">
        此任务使用的 AI 授权已撤回。如需继续分析，请按当前授权新建任务。
      </p>
      <p v-if="task.status === 'CANCELLED' && isActivityOnly && task.error"
        class="feedback" role="status">{{ task.error }}</p>
      <div v-if="task.status === 'FAILED'" class="feedback error" role="alert">
        <strong>任务未完成</strong>
        <p>{{ task.error }}</p>
        <button
          v-if="task.retryable && !task.aiConsentRevoked"
          class="secondary"
          :disabled="busy"
          @click="action('retry')"
        >
          手动重试此任务
        </button>
        <p v-else-if="!task.aiConsentRevoked" class="small">
          此错误不可重试，请按错误信息修正条件后再创建任务。
        </p>
      </div>
      <form
        v-if="task.status === 'WAITING_INPUT' && !task.aiConsentRevoked"
        class="supplement-form"
        @submit.prevent="action('input')"
      >
        <h3>需要你的补充</h3>
        <p class="prose">{{ task.question }}</p>
        <label
          >补充说明<textarea
            v-model="input"
            :required="!hasSourceChanges && !hasNarrowerRange"
            rows="3"
            maxlength="4000"
            placeholder="填写需要补充的信息"
          /></label
        ><label v-if="!task.parentTaskId && task.kind !== 'COMBINED' && !isActivityOnly"
          >指定数据来源（需要时选择）<select v-model="sourceName">
            <option value="">保持当前来源</option>
            <option v-for="source in sources" :key="source">
              {{ source }}
            </option>
          </select></label
        >
        <label v-for="metric in conflicts" :key="metric.key">
          {{ reportMetrics[metric.key][0] }}来源
          <select v-model="selectedSources[metric.key]" :disabled="busy">
            <option value="">保持当前来源</option>
            <option v-for="source in metric.sources" :key="source" :value="source">{{ source }}</option>
          </select>
        </label>
        <div v-if="!task.parentTaskId && task.startDate !== task.endDate">
          <button v-if="!dateRange" type="button" class="secondary" :disabled="busy"
            @click="dateRange = { startDate: task.startDate, endDate: task.endDate }">
            缩短分析日期
          </button>
          <div v-else>
            <div class="form-grid">
              <label>分析开始日期
                <input v-model="dateRange.startDate" type="date" :min="task.startDate"
                  :max="dateRange.endDate || task.endDate" required :disabled="busy" />
              </label>
              <label>分析结束日期
                <input v-model="dateRange.endDate" type="date" :min="dateRange.startDate || task.startDate"
                  :max="task.endDate" required :disabled="busy" />
              </label>
            </div>
            <button type="button" class="secondary" :disabled="busy" @click="dateRange = null">保持当前日期</button>
          </div>
        </div>
        <p v-if="hasSourceChanges || hasNarrowerRange" class="footnote">
          提交后按新的来源和日期重新取数，之前的统计和执行记录会被清除。
        </p>
        <button :disabled="busy">补充并继续</button>
      </form>
      <section v-if="task.answer" class="answer-section">
        <h3>分析结果</h3>
        <div class="prose">{{ task.answer }}</div>
      </section>
      <section v-if="task.knowledgeEvidence" class="references">
        <h3>参考资料</h3>
        <KnowledgeReferences v-if="task.knowledgeEvidence.references.length"
          :references="task.knowledgeEvidence.references" :published-ids="task.publishedReferenceIds" />
        <p v-else-if="task.knowledgeEvidence.matchedCount === 0">本次知识检索未找到匹配资料。</p>
        <p v-else>本次检索找到 {{ task.knowledgeEvidence.matchedCount }} 条资料，当前结果没有引用。</p>
      </section>
      <CombinedAnalysisSummary v-if="task.statistics && 'metrics' in task.statistics"
        :statistics="task.statistics" :can-resolve="conflicts.length > 0" />
      <SleepSummary
        v-else-if="task.statistics"
        :statistics="task.statistics"
        link-records
      /><DraftEditor
        v-if="task.status === 'WAITING_CONFIRMATION' && task.draft"
        :key="task.draft.version"
        :task-id="task.id"
        :draft="task.draft"
        @updated="update"
        @confirmed="confirmed"
      />
      <form v-if="!task.aiConsentRevoked && task.status === 'COMPLETED' && !task.templateId &&
        (task.kind !== 'REPORT' || task.reportId)"
        class="supplement-form" @submit.prevent="askFollowup">
        <label>继续追问
          <textarea v-model="followupQuestion" required maxlength="2000" rows="3"
            :disabled="busy" aria-describedby="followup-scope" />
        </label>
        <p id="followup-scope" class="small muted">
          沿用 {{ task.startDate }} 至 {{ task.endDate }} 和原来源筛选，重新查询数据。追问为只读分析。
        </p>
        <button :disabled="busy">发送追问</button>
      </form>
      <div v-if="task.planId || task.reportId" class="result-links">
        <RouterLink
          v-if="task.planId"
          class="button"
          :to="{ path: '/plans', query: { id: task.planId } }"
          >查看已确认计划</RouterLink
        ><RouterLink
          v-if="task.reportId"
          class="button"
          :to="{ path: '/reports', query: { id: task.reportId } }"
          >查看睡眠报告</RouterLink
        >
      </div>
      <section class="task-steps">
        <h3>执行过程</h3>
        <p v-if="!task.steps.length" class="muted small">
          暂时还没有步骤记录。
        </p>
        <ol v-else class="timeline">
          <li v-for="step in task.steps" :key="step.id">
            <div class="step-heading">
              <strong>{{ step.name }}</strong
              ><span
                class="tag"
                :class="{ danger: step.status === 'FAILED' }"
                >{{ statusText[step.status] || step.status }}</span
              >
            </div>
            <p v-if="step.inputSummary" class="small">
              输入：{{ step.inputSummary }}
            </p>
            <p v-if="step.outputSummary" class="small prose">
              输出：{{ step.outputSummary }}
            </p>
            <time class="small muted">{{
              step.createdAt.replace("T", " ")
            }}</time>
          </li>
        </ol>
      </section>
      <div
        v-if="
          [
            'QUEUED',
            'RUNNING',
            'WAITING_INPUT',
            'WAITING_CONFIRMATION',
          ].includes(task.status)
        "
        class="task-footer"
      >
        <button class="secondary" :disabled="busy" @click="action('cancel')">
          取消此任务</button
        ><span class="small muted">取消后不会继续读取数据或执行工具。</span>
      </div></template
    >
  </section>
</template>
