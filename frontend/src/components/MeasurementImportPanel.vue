<script setup lang="ts">
import { computed, onMounted, ref, watch } from "vue";
import { api, ApiError, errorMessage, json } from "../api";
import { downloadImportTemplate, getImportTemplate } from "../import-template";
import StateNotice from "./StateNotice.vue";

interface Batch {
  id: number;
  status: "PREVIEW" | "CONFIRMED";
  totalRows: number;
  importFormat: "CSV" | "APPLE_HEALTH" | "MI_FITNESS";
  skippedRows: number;
  duplicateRows: number;
  insertedRows: number;
  firstMeasurement: string;
  lastMeasurement: string;
  createdAt: string;
  confirmedAt: string | null;
}
interface Preview {
  batch: Batch;
  sources: string[];
  rows: { rowNumber: number; measuredAt: string; value: number; sourceName: string; note: string }[];
}

const props = defineProps<{ module: "weight" | "heart-rate" }>();
const emit = defineEmits<{ imported: [] }>();
const path = computed(() => `/${props.module}/imports`);
const metric = computed(() => props.module === "weight" ? "体重" : "心率");
const unit = computed(() => props.module === "weight" ? "千克" : "次/分");
const file = ref<File>();
const format = ref<Batch["importFormat"]>("CSV");
const formatLabels = { CSV: "CSV", APPLE_HEALTH: "苹果健康", MI_FITNESS: "Mi Fitness" };
const usesMiFitnessArchive = computed(() => format.value === "MI_FITNESS" && /\.zip$/i.test(file.value?.name ?? ""));
const sourceIds = ref<string[]>([]);
const selectedSid = ref("");
const zipPassword = ref("");
const extractedCsv = ref<File>();
const input = ref<HTMLInputElement>();
const preview = ref<Preview>();
const batches = ref<Batch[]>([]);
const busy = ref(false);
const message = ref("");
const error = ref("");
const historyError = ref("");
const historyLoading = ref(false);
const templateBusy = ref(false);
const templateError = ref("");
const templateNote = ref("");
function resetPreview() {
  preview.value = undefined;
  error.value = "";
  message.value = "";
}
function resetFile() {
  file.value = undefined;
  sourceIds.value = [];
  selectedSid.value = "";
  zipPassword.value = "";
  extractedCsv.value = undefined;
}
watch(format, () => {
  resetFile();
  resetPreview();
});

async function loadHistory() {
  historyLoading.value = true;
  historyError.value = "";
  try {
    batches.value = await api<Batch[]>(path.value);
  } catch (cause) {
    historyError.value = errorMessage(cause);
  } finally {
    historyLoading.value = false;
  }
}

async function upload(selected: File) {
  busy.value = true;
  resetPreview();
  try {
    let uploadFile = selected;
    if (usesMiFitnessArchive.value) {
      if (!extractedCsv.value) {
        const { extractMiFitnessCsv } = await import("../mi-fitness-archive");
        extractedCsv.value = await extractMiFitnessCsv(selected, zipPassword.value);
        zipPassword.value = "";
      }
      uploadFile = extractedCsv.value;
    }
    const body = new FormData();
    body.append("file", uploadFile);
    body.append("format", format.value);
    if (selectedSid.value) body.append("miFitnessSid", selectedSid.value);
    preview.value = await api<Preview>(`${path.value}/preview`, { method: "POST", body });
    input.value!.value = "";
    resetFile();
    await loadHistory();
  } catch (cause) {
    if (cause instanceof ApiError && cause.code === "MI_FITNESS_SOURCE_REQUIRED" &&
        Array.isArray(cause.details?.sourceIds)) {
      sourceIds.value = cause.details.sourceIds;
    } else {
      error.value = errorMessage(cause);
    }
  } finally {
    busy.value = false;
  }
}

function selectFile(event: Event) {
  resetFile();
  resetPreview();
  file.value = (event.target as HTMLInputElement).files?.[0];
}

async function openPreview(id: number) {
  busy.value = true;
  resetPreview();
  try {
    preview.value = await api<Preview>(`${path.value}/${id}`);
  } catch (cause) {
    error.value = errorMessage(cause);
  } finally {
    busy.value = false;
  }
}

async function confirm(id: number) {
  busy.value = true;
  message.value = "";
  error.value = "";
  try {
    const batch = await api<Batch>(`${path.value}/${id}/confirm`, json("POST"));
    message.value = `批次 #${batch.id} 已确认，写入 ${batch.insertedRows} 条，跳过重复 ${batch.duplicateRows} 条。`;
    preview.value = undefined;
    emit("imported");
    await loadHistory();
  } catch (cause) {
    error.value = errorMessage(cause);
  } finally {
    busy.value = false;
  }
}

async function template() {
  templateBusy.value = true;
  templateError.value = "";
  try {
    const data = await getImportTemplate(props.module === "weight" ? "WEIGHT" : "HEART_RATE");
    templateNote.value = data.instructions;
    downloadImportTemplate(data);
  } catch (cause) {
    templateError.value = errorMessage(cause);
  } finally {
    templateBusy.value = false;
  }
}

const time = (value: string) => value.replace("T", " ");
onMounted(loadHistory);
</script>

<template>
  <section id="measurement-import" class="panel">
    <div class="section-heading">
      <h2>导入{{ metric }}记录</h2>
      <button v-if="format === 'CSV'" type="button" class="secondary" :disabled="templateBusy" @click="template">下载空白模板</button>
    </div>
    <p v-if="format === 'CSV'" class="muted">使用 UTF-8，测量时间按档案时区填写，如 2026-01-01T08:00:00。{{ metric }}单位为{{ unit }}。</p>
    <p v-else-if="format === 'APPLE_HEALTH'" class="muted">选择苹果健康的 export.xml 或导出 ZIP。本次仅读取{{ metric }}，原时间转换到档案时区。</p>
    <p v-else class="muted">选择小米运动健康导出的 ZIP 或健康明细 CSV。本次仅读取{{ metric }}，测量时间转换到档案时区。</p>
    <p v-if="templateNote" class="prose muted">{{ templateNote }}</p>
    <p v-if="templateError" class="feedback error" role="alert">{{ templateError }}</p>
    <form class="filter-bar" @submit.prevent="file && upload(file)">
      <label>文件格式
        <select v-model="format" :disabled="busy">
          <option value="CSV">通用 CSV</option>
          <option value="APPLE_HEALTH">苹果健康 XML / ZIP</option>
          <option value="MI_FITNESS">Mi Fitness CSV / ZIP</option>
        </select>
      </label>
      <label>选择文件
        <input :key="format" ref="input" type="file" :accept="format === 'CSV' ? '.csv,text/csv' : format === 'MI_FITNESS' ? '.csv,.zip' : '.xml,.zip'" :disabled="busy" required
          @change="selectFile" />
      </label>
      <label v-if="usesMiFitnessArchive && !extractedCsv">ZIP 解压密码（如有）
        <input v-model="zipPassword" type="password" autocomplete="off" :disabled="busy" />
      </label>
      <label v-if="sourceIds.length">本批设备来源
        <select v-model="selectedSid" :disabled="busy" required @change="resetPreview">
          <option value="" disabled>选择设备来源 Sid</option>
          <option v-for="sid in sourceIds" :key="sid" :value="sid">{{ sid }}</option>
        </select>
      </label>
      <button :disabled="busy || !file">上传并预览</button>
    </form>
    <p v-if="error" class="feedback error" role="alert">{{ error }}</p>
    <p v-if="message" class="feedback success" role="status">{{ message }}</p>
    <div v-if="preview && preview.batch.status === 'PREVIEW'">
      <h3>批次 #{{ preview.batch.id }} · 导入预览</h3>
      <p>测量时间 {{ time(preview.batch.firstMeasurement) }} 至 {{ time(preview.batch.lastMeasurement) }}</p>
      <p>来源 {{ preview.sources.join("、") }} · 可导入 {{ preview.batch.totalRows - preview.batch.duplicateRows }} 条 · 重复 {{ preview.batch.duplicateRows }} 条</p>
      <p v-if="preview.batch.importFormat === 'APPLE_HEALTH'">已跳过 {{ preview.batch.skippedRows }} 条其他指标记录。</p>
      <p v-if="preview.batch.importFormat === 'MI_FITNESS'">已跳过 {{ preview.batch.skippedRows }} 条其他指标、其他设备或零值占位记录。</p>
      <details open>
        <summary>测量明细（文件内去重后，最多显示 20 条）</summary>
        <div class="table-wrap">
          <table>
            <thead><tr>
              <th scope="col">{{ preview.batch.importFormat === "APPLE_HEALTH" ? "记录序号" : "CSV 位置（含表头）" }}</th>
              <th scope="col">测量时间（档案时区）</th><th scope="col">{{ metric }}（{{ unit }}）</th>
              <th scope="col">来源</th><th scope="col">备注</th>
            </tr></thead>
            <tbody>
              <tr v-for="row in preview.rows" :key="row.rowNumber">
                <td>{{ row.rowNumber }}</td><td>{{ time(row.measuredAt) }}</td><td>{{ row.value }}</td>
                <td>{{ row.sourceName }}</td><td>{{ row.note || "—" }}</td>
              </tr>
            </tbody>
          </table>
        </div>
      </details>
      <button type="button" :disabled="busy" @click="confirm(preview.batch.id)">确认导入</button>
    </div>
    <details>
      <summary>最近 50 个导入批次</summary>
      <StateNotice :loading="historyLoading" :error="historyError" @retry="loadHistory" />
      <template v-if="!historyLoading && !historyError">
        <p v-if="!batches.length" class="muted">暂无导入批次。</p>
        <div v-else class="table-wrap">
          <table>
            <thead><tr><th>批次</th><th>预览时间</th><th>测量时间范围</th><th>测量条数</th><th>写入 / 重复</th><th>状态</th></tr></thead>
            <tbody>
              <tr v-for="batch in batches" :key="batch.id">
                <td>#{{ batch.id }}</td>
                <td>{{ time(batch.createdAt) }}</td>
                <td>{{ time(batch.firstMeasurement) }} 至 {{ time(batch.lastMeasurement) }}</td>
                <td>{{ batch.totalRows }} · {{ formatLabels[batch.importFormat] }}</td>
                <td>{{ batch.status === "CONFIRMED" ? `${batch.insertedRows} / ${batch.duplicateRows}` : "—" }}</td>
                <td>
                  <span v-if="batch.status === 'CONFIRMED'">已确认</span>
                  <button v-else type="button" class="secondary" :disabled="busy"
                    @click="openPreview(batch.id)">继续确认</button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </template>
    </details>
  </section>
</template>
