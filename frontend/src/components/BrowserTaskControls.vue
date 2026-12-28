<script setup lang="ts">
import { computed, watch } from 'vue'
import { browserActions, needsBrowserPage, validBrowserPage, type ToolGrant } from '../domain/crewBrowser'

const props = defineProps<{ disabled: boolean; single?: boolean }>()
const draft = defineModel<ToolGrant>({ required: true })
const choices = computed(() => props.single
  ? [{ key: 'BROWSER', name: '读取指定页面' }, ...browserActions] : browserActions)
const needsUrl = computed(() => needsBrowserPage(draft.value.tools))
const invalid = computed(() => needsUrl.value && !validBrowserPage(draft.value.browserUrl))
const hasForm = computed(() => draft.value.tools.includes('BROWSER_FORM'))
const download = computed(() => draft.value.tools.includes('BROWSER_DOWNLOAD'))
watch(hasForm, allowed => {
  if (!allowed) draft.value.tools = draft.value.tools.filter(key => key !== 'BROWSER_SUBMIT')
})
</script>

<template>
  <div class="browser-actions">
    <component :is="single ? 'div' : 'details'">
      <summary v-if="!single">本机浏览器操作 · 下载、填写和提交</summary>
      <p>分别授权，仅在{{ single ? '本次协作' : '工单' }}明确要求时操作。请勿填写密码、验证码等敏感信息。</p>
      <div class="choices">
        <label v-for="tool in choices" :key="tool.key">
          <input v-model="draft.tools" type="checkbox" :value="tool.key"
            :disabled="disabled || (tool.key === 'BROWSER_SUBMIT' && !hasForm)"/>
          {{ tool.name }}
        </label>
      </div>
      <p v-if="download">仅下载同一站点的 CSV、Excel 或 PDF，保存在本机下载目录的 Databuddy 文件夹。多个链接时请写明文件名。</p>
      <p v-if="hasForm">请在{{ single ? '协作任务' : '工单' }}中每行写一个字段，如「主题：每周总结」。仅授权填写时不会提交。仅支持普通静态表单，不支持审批、支付或文件上传。</p>
      <p v-if="draft.tools.includes('BROWSER_SUBMIT')" class="warning">{{ single ? '协作任务' : '工单' }}还须明确写出「提交表单」。每次提交前，必须由你在本机弹窗核对并确认。</p>
      <p v-else-if="!hasForm" class="ux-caption">先允许填写，才能单独授权申请提交。每次提交仍需你在本机确认。</p>
    </component>
    <template v-if="needsUrl">
      <label class="page">
        <span>{{ !hasForm && !download ? '只读页面地址' : '指定页面地址' }}</span>
        <input v-model="draft.browserUrl" type="url" inputmode="url" :disabled="disabled" autocomplete="off"
          spellcheck="false" placeholder="https://example.com/report" :aria-invalid="invalid"/>
      </label>
      <p v-if="invalid" class="warning" role="alert">请使用 HTTPS 完整域名和固定页面路径，去掉账号、参数、片段和特殊字符。</p>
      <p>浏览器权限仅适用于这个完整地址。请先在本机桌面助手的独立浏览器中登录并打开此页。</p>
    </template>
  </div>
</template>

<style scoped>
.browser-actions, .page { display: grid; grid-template-columns: minmax(0,1fr); gap: 8px; }
summary { cursor: pointer; padding-block: 8px; min-height: 36px; }
p { margin: 0; }
.choices { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(168px, 100%),1fr)); gap: 0 8px; margin-block: 8px; }
.choices label { display: flex; align-items: center; gap: 8px; min-height: 36px; cursor: pointer; }
.choices input { margin: 0; width: 16px; height: 16px; }
.page input { min-width: 0; width: 100%; min-height: 36px; padding: 6px 8px; border: 1px solid var(--line); border-radius: 6px; font: inherit; box-sizing: border-box; }
.warning { color: #834509; }
:is(summary, input):focus-visible { outline: 2px solid var(--el-color-primary); outline-offset: 2px; }
</style>
