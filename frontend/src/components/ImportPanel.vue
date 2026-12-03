<script setup lang="ts">
import { computed, nextTick, onMounted, reactive, ref, watch } from "vue";
import { Download, Upload } from "@lucide/vue";
import { api, ApiError, errorMessage, json } from "../api";
import { downloadImportTemplate, getImportTemplate } from "../import-template";
import type {
  ImportBatch,
  ImportPreview,
  Profile,
  WearableSource,
} from "../types";
import {
  sourceApps,
  deviceBrands,
  deviceTypes,
  wearableLabel,
} from "../wearables";
import StateNotice from "./StateNotice.vue";
const emit = defineEmits<{ imported: [] }>();
const format = ref<ImportBatch["format"]>("CSV");
const formatLabels = { CSV: "通用 CSV", APPLE_HEALTH: "苹果健康", MI_FITNESS: "Mi Fitness 明细 CSV", HUAWEI_HEALTH: "华为运动健康 JSON" };
const fileTypes = {
  CSV: ".csv,text/csv",
  APPLE_HEALTH: ".xml,.zip,application/xml,application/zip",
  MI_FITNESS: ".csv,.zip,text/csv,application/zip",
  HUAWEI_HEALTH: ".json,application/json",
};
const device = reactive<WearableSource>({
  sourceApp: "MI_FITNESS",
  deviceBrand: "OTHER",
  deviceType: "OTHER",
  deviceModel: "",
});
const profileTimezone = ref("");
const timezone = ref(""),
  file = ref<File | null>(null),
  preview = ref<ImportPreview | null>(null),
  result = ref<ImportBatch | null>(null),
  batches = ref<ImportBatch[]>([]);
const archivePassword = ref("");
const extractedCsv = ref<File>();
const sourceIds = ref<string[]>([]);
const selectedSid = ref("");
const usesMiFitnessArchive = computed(() => format.value === "MI_FITNESS" &&
  file.value?.name.toLowerCase().endsWith(".zip"));
const loading = ref(true),
  error = ref(""),
  actionError = ref(""),
  busy = ref(false),
  previewPage = ref(1);
const previewTitle = ref<HTMLElement>();
const rows = computed(
  () =>
    preview.value?.rows.slice(
      (previewPage.value - 1) * 20,
      previewPage.value * 20,
    ) || [],
);
watch(format, (_, previous) => {
  if (previous === "HUAWEI_HEALTH") {
    device.sourceApp = "OTHER";
    device.deviceBrand = "OTHER";
  }
  if (format.value === "MI_FITNESS") device.sourceApp = "MI_FITNESS";
  if (format.value === "HUAWEI_HEALTH") {
    device.sourceApp = "HUAWEI_HEALTH";
    device.deviceBrand = "HUAWEI";
  }
  file.value = null;
});
watch(file, () => {
  archivePassword.value = "";
  extractedCsv.value = undefined;
  sourceIds.value = [];
  selectedSid.value = "";
  preview.value = null;
  result.value = null;
  actionError.value = "";
});
watch(selectedSid, () => {
  preview.value = null;
  result.value = null;
  actionError.value = "";
});
async function load() {
  loading.value = true;
  error.value = "";
  try {
    const [profile, history] = await Promise.all([
      api<Profile>("/profile"),
      api<ImportBatch[]>("/imports"),
    ]);
    timezone.value = profile.timezone;
    profileTimezone.value = profile.timezone;
    batches.value = history;
  } catch (cause) {
    error.value = errorMessage(cause);
  } finally {
    loading.value = false;
  }
}
function selectFile(event: Event) {
  file.value = (event.target as HTMLInputElement).files?.[0] || null;
}
const templateNote = ref("");
const templateError = ref("");
async function template() {
  templateError.value = "";
  try {
    const data = await getImportTemplate("SLEEP");
    templateNote.value = data.instructions;
    downloadImportTemplate(data);
  } catch (cause) {
    templateError.value = errorMessage(cause);
  }
}
async function upload() {
  if (!file.value) return;
  busy.value = true;
  actionError.value = "";
  preview.value = null;
  result.value = null;
  try {
    let uploadFile = file.value;
    if (usesMiFitnessArchive.value) {
      if (!extractedCsv.value) {
        const { extractMiFitnessCsv } = await import("../mi-fitness-archive");
        extractedCsv.value = await extractMiFitnessCsv(uploadFile, archivePassword.value);
        archivePassword.value = "";
      }
      uploadFile = extractedCsv.value;
    }
    const form = new FormData();
    form.append("file", uploadFile);
    form.append("format", format.value);
    for (const [key, value] of Object.entries(device)) form.append(key, value);
    if (format.value === "CSV") form.append("timezone", timezone.value);
    if (selectedSid.value) form.append("miFitnessSid", selectedSid.value);
    preview.value = await api<ImportPreview>("/imports/preview", {
      method: "POST",
      body: form,
    });
    const { rows: _rows, ...batch } = preview.value;
    batches.value.unshift(batch);
    previewPage.value = 1;
  } catch (cause) {
    if (cause instanceof ApiError && cause.code === "MI_FITNESS_SOURCE_REQUIRED" &&
      Array.isArray(cause.details?.sourceIds)) {
      sourceIds.value = cause.details.sourceIds;
    } else {
      actionError.value = errorMessage(cause);
    }
  } finally {
    busy.value = false;
  }
}
async function resume(id: number) {
  busy.value = true;
  actionError.value = "";
  preview.value = null;
  result.value = null;
  try {
    const batch = await api<ImportPreview>(`/imports/${id}`);
    if (batch.status === "CONFIRMED") {
      result.value = batch;
      emit("imported");
      await load();
      return;
    }
    preview.value = batch;
    previewPage.value = 1;
    await nextTick();
    previewTitle.value?.focus();
  } catch (cause) {
    actionError.value = errorMessage(cause);
  } finally {
    busy.value = false;
  }
}

async function confirm() {
  if (!preview.value) return;
  busy.value = true;
  actionError.value = "";
  try {
    result.value = await api<ImportBatch>(
      `/imports/${preview.value.id}/confirm`,
      json("POST"),
    );
    preview.value = null;
    emit("imported");
    await load();
  } catch (cause) {
    actionError.value = errorMessage(cause);
  } finally {
    busy.value = false;
  }
}
onMounted(load);
</script>
<template>
  <section id="sleep-import" class="panel">
    <p v-if="templateError" class="feedback error" role="alert">{{ templateError }}</p>
    <p v-if="templateNote" class="prose muted">{{ templateNote }}</p>
    <div class="section-heading">
      <div>
        <h2>可穿戴设备数据导入</h2>
        <p>小米、红米及其他品牌共用导入流程，先预览再确认写入睡眠记录。</p>
      </div>
      <button
        v-if="format === 'CSV'"
        type="button"
        class="secondary"
        @click="template"
      >
        <Download :size="16" />下载空白模板
      </button>
    </div>
    <StateNotice :loading="loading" :error="error" @retry="load" /><template
      v-if="!loading && !error"
      ><form class="form-grid" @submit.prevent="upload">
        <label
          >数据来源 App
          <select v-model="device.sourceApp" :disabled="busy || format === 'MI_FITNESS' || format === 'HUAWEI_HEALTH'">
            <option
              v-for="(label, value) in sourceApps"
              :key="value"
              :value="value"
            >
              {{ label }}
            </option>
          </select>
        </label>
        <label
          >设备品牌
          <select v-model="device.deviceBrand" :disabled="busy || format === 'HUAWEI_HEALTH'">
            <option
              v-for="(label, value) in deviceBrands"
              :key="value"
              :value="value"
            >
              {{ label }}
            </option>
          </select>
        </label>
        <label
          >设备类型
          <select v-model="device.deviceType" :disabled="busy">
            <option
              v-for="(label, value) in deviceTypes"
              :key="value"
              :value="value"
            >
              {{ label }}
            </option>
          </select>
        </label>
        <label
          >设备型号（选填）
          <input
            v-model="device.deviceModel"
            :disabled="busy"
            maxlength="80"
            placeholder="填写实际型号，如 Redmi Watch 系列"
          />
        </label>
        <label
          >文件格式
          <select v-model="format" :disabled="busy">
            <option value="CSV">通用睡眠 CSV（各品牌）</option>
            <option value="MI_FITNESS">Mi Fitness CSV / ZIP（睡眠，待样本验收）</option>
            <option value="HUAWEI_HEALTH">华为运动健康 JSON（睡眠，待样本验收）</option>
            <option value="APPLE_HEALTH">苹果健康 XML / ZIP（睡眠）</option>
          </select>
        </label>
        <label
          >{{ format === "CSV" ? "CSV 文件" : "健康导出文件"
          }}<input
            :key="format"
            type="file"
            :accept="fileTypes[format]"
            :disabled="busy"
            required
            @change="selectFile" /></label
        ><label v-if="format === 'CSV'"
          >文件时区<input
            v-model="timezone"
            required
            placeholder="Asia/Shanghai"
        /></label>
        <label v-if="usesMiFitnessArchive && !extractedCsv">
          ZIP 解压密码（如有）
          <input v-model="archivePassword" type="password" autocomplete="off" :disabled="busy" />
        </label>
        <label v-if="sourceIds.length">
          Mi Fitness 睡眠设备来源（Sid）
          <select v-model="selectedSid" :disabled="busy" required>
            <option value="" disabled>选择本批要导入的设备</option>
            <option v-for="sid in sourceIds" :key="sid" :value="sid">{{ sid }}</option>
          </select>
          <small>可对照导出包的 <code>hlth_center_data_source.csv</code> 确认编号和设备。</small>
        </label>
        <div class="span-all actions">
          <button :disabled="busy || !file || (sourceIds.length > 0 && !selectedSid)">
            <Upload :size="16" />{{ busy ? "处理中…" : "上传并预览" }}
          </button>
        </div>
      </form>
      <p v-if="format === 'CSV'" class="footnote">
        最多 10 MB / 10,000 行。表头为
        startTime,endTime,sourceName,note；时间格式如
        2026-11-01T23:00:00。此处格式仅作说明，请填入自己的真实数据。
        不同设备请使用不同的
        sourceName。
      </p>
      <p v-else-if="format === 'MI_FITNESS'" class="footnote">
        可选择小米账号导出的 ZIP（最多 100 MB），或含睡眠分期的 <code>hlth_center_fitness_data.csv</code> 明细文件。
        ZIP 在浏览器解压，只上传明细 CSV（最多 10 MB）。文件有多个设备时，可逐个选择预览和确认。时间换算为档案时区 {{ profileTimezone }}。
      </p>
      <p v-else-if="format === 'HUAWEI_HEALTH'" class="footnote">
        选择华为数据副本解压后的专业睡眠明细 JSON（最多 10 MB）。预览深睡、浅睡、REM 和午睡区间，时间换算为档案时区 {{ profileTimezone }}。
      </p>
      <p v-else class="footnote">
        上传苹果健康导出的 export.xml 或包含该文件的 ZIP，单文件最多 100 MB，
        ZIP 展开内容最多 500 MB、10,000 个文件条目；每批最多 10,000 条睡眠记录。
        未分期、核心、深睡、REM
        纳入睡眠时长；清醒、在床及其他健康指标跳过并计数。
        时间按原始偏移换算为档案时区
        {{ profileTimezone }}。此处为文件导入，不含设备自动同步。
      </p>
      <p class="footnote">
        每批对应同一设备，所选 App、品牌、类型及型号会保存到批次和正式记录。当前接入方式为手动文件导入。
      </p>
      <p v-if="actionError" class="feedback error" role="alert">
        {{ actionError }}
      </p>
      <p v-if="result" class="feedback success" role="status">
        导入完成：写入 {{ result.insertedRows }} 条，重复
        {{ result.duplicateRows }} 条，无效 {{ result.invalidRows }} 条。
        <template v-if="result.format !== 'CSV'">
          跳过 {{ result.skippedRows }} 条，不支持
          {{ result.unsupportedRows }} 条。
        </template>
        {{ wearableLabel(result) }}。
      </p>
      <div v-if="preview" class="import-preview">
        <div class="section-heading">
          <div>
            <h3 ref="previewTitle" tabindex="-1">睡眠导入预览 · 批次 #{{ preview.id }}</h3>
            <p>{{ wearableLabel(preview) }} · 核对下方来源与时间后确认。</p>
            <p v-if="preview.firstStartTime && preview.lastEndTime">
              有效记录时间（档案时区） {{ preview.firstStartTime.replace("T", " ") }}
              至 {{ preview.lastEndTime.replace("T", " ") }}
            </p>
            <p>
              文件共 {{ preview.totalRows }} 条记录 · {{ preview.format === "MI_FITNESS" ? "有效睡眠分期" : "有效" }}
              {{ preview.validRows }} · 无效 {{ preview.invalidRows }} · 重复
              {{ preview.duplicateRows }}
              <template v-if="preview.format !== 'CSV'">
                · 跳过 {{ preview.skippedRows }} · 不支持
                {{ preview.unsupportedRows }}
              </template>
            </p>
          </div>
          <button :disabled="busy || preview.validRows === 0" @click="confirm">
            确认导入有效记录
          </button>
        </div>
        <div class="table-wrap">
          <table>
            <thead>
              <tr>
                <th>
                  {{ preview.format === "CSV" ? "行号" : "记录序号" }}
                </th>
                <th>入睡 / 醒来</th>
                <th>归属日期</th>
                <th>来源</th>
                <th>校验结果</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="row in rows" :key="row.rowNumber">
                <td>{{ row.rowNumber }}</td>
                <td>
                  {{ row.startTime || "—" }}<br />{{ row.endTime || "—" }}
                </td>
                <td>{{ row.sleepDate || "—" }}</td>
                <td>
                  {{ row.sourceName || "—" }}
                  <p v-if="row.note" class="small">{{ row.note }}</p>
                </td>
                <td>
                  <span :class="row.valid ? 'tag' : 'tag danger'">{{
                    row.valid ? "有效" : "未纳入"
                  }}</span>
                  <p v-if="row.error" class="small">{{ row.error }}</p>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <p v-if="!preview.rows.length" class="notice empty">
          该文件没有可预览的睡眠条目。请核对导出范围和上述跳过、不支持数量。
        </p>
        <div class="pagination">
          <button
            class="secondary"
            :disabled="previewPage === 1"
            @click="previewPage--"
          >
            上一页</button
          ><span
            >{{ previewPage }} /
            {{ Math.max(1, Math.ceil(preview.rows.length / 20)) }}</span
          ><button
            class="secondary"
            :disabled="previewPage * 20 >= preview.rows.length"
            @click="previewPage++"
          >
            下一页
          </button>
        </div>
      </div>
      <details class="data-details">
        <summary>导入批次记录（{{ batches.length }}）</summary>
        <p v-if="!batches.length" class="muted">还没有导入批次。</p>
        <div v-else class="table-wrap">
          <table>
            <thead>
              <tr>
                <th>批次</th>
                <th>格式</th>
                <th>App / 设备</th>
                <th>状态</th>
                <th>总记录数</th>
                <th>有效 / 无效 / 重复</th>
                <th>跳过 / 不支持</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="batch in batches" :key="batch.id">
                <td>#{{ batch.id }}</td>
                <td>
                  {{ formatLabels[batch.format] }}
                </td>
                <td>{{ wearableLabel(batch) }}</td>
                <td>
                  <span v-if="batch.status === 'CONFIRMED'">已确认</span>
                  <button v-else type="button" class="secondary" :disabled="busy" @click="resume(batch.id)">
                    继续核对
                  </button>
                </td>
                <td>{{ batch.totalRows }}</td>
                <td>
                  {{ batch.validRows }} / {{ batch.invalidRows }} /
                  {{ batch.duplicateRows }}
                </td>
                <td>{{ batch.skippedRows }} / {{ batch.unsupportedRows }}</td>
              </tr>
            </tbody>
          </table>
        </div>
      </details></template
    >
  </section>
</template>
