<script lang="ts" setup>
import { computed, onMounted, provide, reactive, unref, watch } from 'vue'
import icon_info_outlined_1 from '@/assets/svg/icon_info_outlined_1.svg'
import { useI18n } from 'vue-i18n'
import PlatformParam from './xpack/PlatformParam.vue'
import { request } from '@/utils/request'
import { formatArg } from '@/utils/utils'
const { t } = useI18n()

const state = reactive({
  parameterForm: reactive<any>({
    'chat.sqlbot_name': 'SQLBot',
    'chat.hide_thinking_block': false,
    'chat.expand_thinking_block': false,
    'chat.limit_rows': false,
    'chat.show_sql': false,
    'chat.show_log': false,
    'chat.table_recall_mode': 'economical',
    'chat.table_recall_retrieval_mode': 'hybrid',
    'chat.table_recall_semantic_weight': 0.7,
    'chat.table_recall_top_k': 20,
    'chat.table_recall_top_n': 10,
    'chat.table_recall_similarity': 0.5,
    'chat.sql_cache_enabled': true,
    'chat.sql_cache_similarity': 0.85,
    'chat.sql_cache_retain_days': 7,
  }),
})
provide('parameterForm', state.parameterForm)
// Dify 约束：经济型索引只有全文检索，语义/混合/权重/重排仅在质量型下可用
const isHighQuality = computed(() =>
  state.parameterForm['chat.table_recall_mode'] === 'high_quality')
// Dify 权重：语义权重 + 关键词权重 = 1，UI 两侧同时显示
const semanticWeight = computed(() => {
  const v = Number(state.parameterForm['chat.table_recall_semantic_weight'])
  return Number.isFinite(v) ? Math.min(1, Math.max(0, v)) : 0.7
})
const keywordWeight = computed(() => Number((1 - semanticWeight.value).toFixed(2)))
// Dify：检索方式是权重的预设——语义=1、全文=0、混合=滑块值；双向联动
let syncing = false
watch(
  () => state.parameterForm['chat.table_recall_retrieval_mode'],
  (mode) => {
    if (syncing) return
    syncing = true
    if (mode === 'semantic') state.parameterForm['chat.table_recall_semantic_weight'] = 1
    else if (mode === 'full_text') state.parameterForm['chat.table_recall_semantic_weight'] = 0
    syncing = false
  }
)
watch(semanticWeight, (w) => {
  if (syncing) return
  syncing = true
  state.parameterForm['chat.table_recall_retrieval_mode'] =
    w >= 1 ? 'semantic' : w <= 0 ? 'full_text' : 'hybrid'
  syncing = false
})
const loadData = () => {
  request.get('/system/parameter').then((res: any) => {
    if (res) {
      res.forEach((item: any) => {
        if (
          item.pkey?.startsWith('chat') ||
          item.pkey?.startsWith('login') ||
          item.pkey?.startsWith('platform')
        ) {
          if (item.pkey === 'chat.sqlbot_name') {
            if (item.pval && item.pval.trim().length > 0) {
              state.parameterForm[item.pkey] = item.pval
            }
          } else if (
            item.pkey === 'chat.table_recall_top_k' ||
            item.pkey === 'chat.table_recall_top_n' ||
            item.pkey === 'chat.table_recall_semantic_weight' ||
            item.pkey === 'chat.table_recall_similarity' ||
            item.pkey === 'chat.sql_cache_similarity' ||
            item.pkey === 'chat.sql_cache_retain_days'
          ) {
            const num = Number(item.pval)
            state.parameterForm[item.pkey] = Number.isFinite(num) ? num : item.pval
          } else {
            state.parameterForm[item.pkey] = formatArg(item.pval)
          }
        }
      })
      console.log(state.parameterForm)
    }
  })
}

const onContextRecordCountChange = (count: number) => {
  if (count < 0) {
    state.parameterForm['chat.context_record_count'] = 0
  }
  state.parameterForm['chat.context_record_count'] = Math.floor(count)
}

const beforeChange = (): Promise<boolean> => {
  return new Promise((resolve) => {
    if (!state.parameterForm['chat.rows_of_data']) {
      return resolve(true)
    }
    ElMessageBox.confirm(t('parameter.excessive_data_volume'), t('parameter.prompt'), {
      confirmButtonType: 'primary',
      confirmButtonText: t('common.confirm2'),
      cancelButtonText: t('common.cancel'),
      customClass: 'confirm-no_icon confirm_no_icon_parameter',
      autofocus: false,
      callback: (action: any) => {
        resolve(action && action === 'confirm')
      },
    })
  })
}
const buildParam = () => {
  const changedItemArray = Object.keys(state.parameterForm).map((key: string) => {
    return {
      pkey: key,
      pval: Object.prototype.hasOwnProperty.call(state.parameterForm, 'key')
        ? state.parameterForm[key].toString()
        : state.parameterForm[key],
    }
  })
  const formData = new FormData()
  formData.append('data', JSON.stringify(unref(changedItemArray)))
  return formData
}
const saveHandler = () => {
  const param = buildParam()
  request
    .post('/system/parameter', param, {
      headers: {
        'Content-Type': 'multipart/form-data',
      },
    })
    .then(() => {
      ElMessage.success(t('common.save_success'))
    })
}
onMounted(() => {
  loadData()
})
</script>

<template>
  <div class="parameter">
    <div class="title">
      {{ t('parameter.parameter_configuration') }}
    </div>
    <div class="card-container">
      <div class="card">
        <div class="card-title">
          {{ t('parameter.question_count_settings') }}
        </div>
        <el-row>
          <div class="card-item" style="width: 100%">
            <div class="label">
              {{ t('parameter.sqlbot_name') }}
            </div>
            <div class="value">
              <el-input v-model="state.parameterForm['chat.sqlbot_name']" />
            </div>
          </div>
        </el-row>
        <div style="display: grid; grid-template-columns: 1fr 1fr">
          <div class="card-item">
            <div class="label">
              {{ t('parameter.hide_model_thinking_process') }}
            </div>
            <div class="value">
              <el-switch v-model="state.parameterForm['chat.hide_thinking_block']" />
            </div>
          </div>
          <div v-if="!state.parameterForm['chat.hide_thinking_block']" class="card-item">
            <div class="label">
              {{ t('parameter.model_thinking_process') }}

              <el-tooltip effect="dark" :content="t('parameter.closed_by_default')" placement="top">
                <el-icon size="16">
                  <icon_info_outlined_1></icon_info_outlined_1>
                </el-icon>
              </el-tooltip>
            </div>
            <div class="value">
              <el-switch v-model="state.parameterForm['chat.expand_thinking_block']" />
            </div>
          </div>
          <div class="card-item">
            <div class="label">
              {{ t('parameter.rows_of_data') }}
              <el-tooltip
                effect="dark"
                :content="t('parameter.excessive_data_volume')"
                placement="top"
              >
                <el-icon size="16">
                  <icon_info_outlined_1></icon_info_outlined_1>
                </el-icon>
              </el-tooltip>
            </div>
            <div class="value">
              <el-switch
                v-model="state.parameterForm['chat.limit_rows']"
                :before-change="beforeChange"
              />
            </div>
          </div>
          <div class="card-item">
            <div class="label">
              {{ t('parameter.show_sql') }}
            </div>
            <div class="value">
              <el-switch v-model="state.parameterForm['chat.show_sql']" />
            </div>
          </div>
          <div class="card-item">
            <div class="label">
              {{ t('parameter.show_log') }}
            </div>
            <div class="value">
              <el-switch v-model="state.parameterForm['chat.show_log']" />
            </div>
          </div>
          <div class="card-item">
            <div class="label">
              {{ t('parameter.context_record_count') }}
              <el-tooltip
                effect="dark"
                :content="t('parameter.context_record_count_hint')"
                placement="top"
              >
                <el-icon size="16">
                  <icon_info_outlined_1></icon_info_outlined_1>
                </el-icon>
              </el-tooltip>
            </div>
            <div class="value">
              <el-input-number
                v-model.number="state.parameterForm['chat.context_record_count']"
                min="0"
                step="1"
                @change="onContextRecordCountChange"
              />
            </div>
          </div>
        </div>
      </div>

      <!-- 表召回策略（仿 Dify 经济型 / 质量型） -->
      <div class="card">
        <div class="card-title">
          {{ t('parameter.table_recall_title') }}
        </div>
        <div style="display: grid; grid-template-columns: 1fr 1fr">
          <div class="card-item">
            <div class="label">
              {{ t('parameter.table_recall_mode') }}
              <el-tooltip
                effect="dark"
                :content="t('parameter.table_recall_mode_hint')"
                placement="top"
              >
                <el-icon size="16">
                  <icon_info_outlined_1></icon_info_outlined_1>
                </el-icon>
              </el-tooltip>
            </div>
            <div class="value">
              <el-select v-model="state.parameterForm['chat.table_recall_mode']">
                <el-option value="economical" :label="t('parameter.recall_economical')" />
                <el-option value="high_quality" :label="t('parameter.recall_high_quality')" />
              </el-select>
            </div>
          </div>
          <div v-if="!isHighQuality" class="card-item" style="width: 100%">
            <div class="label" style="color: var(--ed-text-color-secondary)">
              {{ t('parameter.economical_hint') }}
            </div>
          </div>
          <div v-if="isHighQuality" class="card-item">
            <div class="label">
              {{ t('parameter.table_recall_retrieval_mode') }}
              <el-tooltip
                effect="dark"
                :content="t('parameter.table_recall_retrieval_mode_hint')"
                placement="top"
              >
                <el-icon size="16">
                  <icon_info_outlined_1></icon_info_outlined_1>
                </el-icon>
              </el-tooltip>
            </div>
            <div class="value">
              <el-select v-model="state.parameterForm['chat.table_recall_retrieval_mode']">
                <el-option value="semantic" :label="t('parameter.retrieval_semantic')" />
                <el-option value="full_text" :label="t('parameter.retrieval_full_text')" />
                <el-option value="hybrid" :label="t('parameter.retrieval_hybrid')" />
              </el-select>
            </div>
          </div>
          <div v-if="isHighQuality" class="card-item">
            <div class="label">
              {{ t('parameter.table_recall_semantic_weight') }}
              <el-tooltip
                effect="dark"
                :content="t('parameter.table_recall_semantic_weight_hint')"
                placement="top"
              >
                <el-icon size="16">
                  <icon_info_outlined_1></icon_info_outlined_1>
                </el-icon>
              </el-tooltip>
            </div>
            <div class="value">
              <el-slider
                v-model="state.parameterForm['chat.table_recall_semantic_weight']"
                :min="0"
                :max="1"
                :step="0.05"
              />
              <div class="weight-values">
                <span class="weight-item">
                  {{ t('parameter.weight_semantic') }}
                  <b>{{ Math.round(semanticWeight * 100) }}%</b>
                </span>
                <span class="weight-item">
                  {{ t('parameter.weight_keyword') }}
                  <b>{{ Math.round(keywordWeight * 100) }}%</b>
                </span>
              </div>
            </div>
          </div>
          <div class="card-item">
            <div class="label">
              {{ isHighQuality ? t('parameter.table_recall_top_k') : t('parameter.recall_count') }}
              <el-tooltip
                effect="dark"
                :content="isHighQuality ? t('parameter.table_recall_top_k_hint') : t('parameter.recall_count_hint')"
                placement="top"
              >
                <el-icon size="16">
                  <icon_info_outlined_1></icon_info_outlined_1>
                </el-icon>
              </el-tooltip>
            </div>
            <div class="value">
              <el-input-number
                v-model.number="state.parameterForm['chat.table_recall_top_k']"
                min="1"
                step="1"
              />
            </div>
          </div>
          <div v-if="isHighQuality" class="card-item">
            <div class="label">
              {{ t('parameter.table_recall_top_n') }}
              <el-tooltip
                effect="dark"
                :content="t('parameter.table_recall_top_n_hint')"
                placement="top"
              >
                <el-icon size="16">
                  <icon_info_outlined_1></icon_info_outlined_1>
                </el-icon>
              </el-tooltip>
            </div>
            <div class="value">
              <el-input-number
                v-model.number="state.parameterForm['chat.table_recall_top_n']"
                min="1"
                step="1"
              />
            </div>
          </div>
          <div v-if="isHighQuality" class="card-item">
            <div class="label">
              {{ t('parameter.table_recall_similarity') }}
              <el-tooltip
                effect="dark"
                :content="t('parameter.table_recall_similarity_hint')"
                placement="top"
              >
                <el-icon size="16">
                  <icon_info_outlined_1></icon_info_outlined_1>
                </el-icon>
              </el-tooltip>
            </div>
            <div class="value">
              <el-input-number
                v-model.number="state.parameterForm['chat.table_recall_similarity']"
                min="0"
                max="1"
                :step="0.05"
                :precision="2"
              />
            </div>
          </div>
        </div>
      </div>

      <!-- SQL 生成缓存（相似问题复用 SQL，数据仍实时查询） -->
      <div class="card">
        <div class="card-title">
          {{ t('parameter.sql_cache_title') }}
        </div>
        <div style="display: grid; grid-template-columns: 1fr 1fr">
          <div class="card-item">
            <div class="label">
              {{ t('parameter.sql_cache_enabled') }}
              <el-tooltip
                effect="dark"
                :content="t('parameter.sql_cache_enabled_hint')"
                placement="top"
              >
                <el-icon size="16">
                  <icon_info_outlined_1></icon_info_outlined_1>
                </el-icon>
              </el-tooltip>
            </div>
            <div class="value">
              <el-switch v-model="state.parameterForm['chat.sql_cache_enabled']" />
            </div>
          </div>
          <div class="card-item">
            <div class="label">
              {{ t('parameter.sql_cache_similarity') }}
              <el-tooltip
                effect="dark"
                :content="t('parameter.sql_cache_similarity_hint')"
                placement="top"
              >
                <el-icon size="16">
                  <icon_info_outlined_1></icon_info_outlined_1>
                </el-icon>
              </el-tooltip>
            </div>
            <div class="value">
              <el-input-number
                v-model.number="state.parameterForm['chat.sql_cache_similarity']"
                :min="0"
                :max="1"
                :step="0.01"
                :precision="2"
                :disabled="!state.parameterForm['chat.sql_cache_enabled']"
              />
            </div>
          </div>
          <div class="card-item">
            <div class="label">
              {{ t('parameter.sql_cache_retain_days') }}
              <el-tooltip
                effect="dark"
                :content="t('parameter.sql_cache_retain_days_hint')"
                placement="top"
              >
                <el-icon size="16">
                  <icon_info_outlined_1></icon_info_outlined_1>
                </el-icon>
              </el-tooltip>
            </div>
            <div class="value">
              <el-input-number
                v-model.number="state.parameterForm['chat.sql_cache_retain_days']"
                :min="0"
                step="1"
              />
            </div>
          </div>
        </div>
      </div>

      <platform-param />
    </div>
    <div class="save" style="margin-top: 16px">
      <el-button type="primary" @click="saveHandler">{{ t('common.save') }}</el-button>
    </div>
  </div>
</template>
<style lang="less">
.confirm_no_icon_parameter {
  .ed-message-box__header {
    margin-bottom: var(--ed-messagebox-padding-primary);
  }
  .ed-message-box__message > p {
    font-size: 14px;
    font-weight: 400;
    line-height: 22px;
  }
}
</style>
<style lang="less" scoped>
.parameter {
  :deep(.ed-radio) {
    --ed-radio-input-height: 16px;
    --ed-radio-input-width: 16px;
  }
  .title {
    font-weight: 500;
    font-size: 20px;
    line-height: 28px;
    margin-bottom: 16px;
  }
  .card-container {
    .card {
      width: 100%;
      border-radius: 12px;
      padding: 16px;
      border: 1px solid #dee0e3;
      display: flex;
      flex-direction: column;
      margin-top: 16px;

      .card-title {
        font-weight: 500;
        font-size: 16px;
        line-height: 24px;
        width: 100%;
      }
      .card-item {
        margin-top: 16px;
        width: calc(50% - 8px);
        .label {
          font-weight: 400;
          font-size: 14px;
          line-height: 22px;
          display: flex;
          align-items: center;

          .ed-icon {
            margin-left: 4px;
          }

          .require::after {
            content: '*';
            color: var(--ed-color-danger);
            margin-left: 4px;
          }
        }

        .value {
          margin-top: 8px;
          line-height: 20px;

          .weight-values {
            display: flex;
            justify-content: space-between;
            margin-top: 6px;
            font-size: 12px;
            color: var(--ed-text-color-regular);

            .weight-item b {
              color: var(--ed-color-primary);
              margin-left: 4px;
            }
          }
        }
      }
    }
  }
}
</style>
