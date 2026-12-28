<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { browserActions, browserExample, missingBrowserPermission, needsBrowserPage, validBrowserPage, type ToolGrant } from '../domain/crewBrowser'

const props = defineProps<{ disabled: boolean; single?: boolean }>()
const draft = defineModel<ToolGrant>({ required: true })
const choices = computed(() => props.single
  ? [{ key: 'BROWSER', name: '读取指定页面' }, ...browserActions] : browserActions)
const needsUrl = computed(() => needsBrowserPage(draft.value.tools))
const selected = (key: string) => computed(() => draft.value.tools.includes(key))
const hasForm = selected('BROWSER_FORM')
const download = selected('BROWSER_DOWNLOAD')
const interactive = selected('BROWSER_INTERACT')
const invalid = computed(() => needsUrl.value && !validBrowserPage(draft.value.browserUrl, interactive.value))
const upload = selected('BROWSER_UPLOAD')
const submit = selected('BROWSER_SUBMIT')
const example = computed(() => browserExample(draft.value.tools))
const exampleText = ref<HTMLElement>()
const copied = ref('')
watch([hasForm, interactive], () => {
  const tools = draft.value.tools
  const next = tools.filter(key => !missingBrowserPermission(key, tools))
  if (tools.length !== next.length) draft.value.tools = next
})
watch(example, () => { copied.value = '' })
async function copyExample() {
  const text = example.value
  if (!text) return
  try {
    await navigator.clipboard.writeText(text)
    if (text === example.value) copied.value = '已复制，请按实际页面修改。'
  } catch {
    if (text !== example.value || !exampleText.value) return
    const range = document.createRange()
    range.selectNodeContents(exampleText.value)
    const selection = window.getSelection()
    selection?.removeAllRanges()
    selection?.addRange(range)
    copied.value = '请手动复制示例文字。'
  }
}
</script>

<template>
  <div class="browser-actions">
    <component :is="single ? 'div' : 'details'">
      <summary v-if="!single">本机浏览器操作 · 动态网页、文件和表单</summary>
      <p>仅按{{ single ? '本次说明' : '工单要求' }}操作。提交需先允许填写表单，上传需先允许操作动态网页。</p>
      <div class="choices">
        <label v-for="tool in choices" :key="tool.key">
          <input v-model="draft.tools" type="checkbox" :value="tool.key"
            :disabled="disabled || missingBrowserPermission(tool.key, draft.tools)"/>
          {{ tool.name }}
        </label>
      </div>
      <p v-if="interactive">可点击、搜索、翻页、滚动和等待。读取正文等操作需另行授权，重要操作请在本机确认。</p>
      <p v-if="hasForm && interactive" class="warning">填写或选择后，网站可能立即自动保存。请先在本机核对字段和值。</p>
      <p v-else-if="hasForm">普通表单每行写一个字段，如「主题：每周总结」。需要点击或选择选项时，请勾选「操作动态网页」。</p>
      <p v-if="submit" class="warning">{{ interactive ? '请把「提交表单」写在最后一步。' : '请明确写出「提交表单」。' }}提交前请在本机核对网站和字段并确认。</p>
      <p v-if="upload" class="warning">请写上传控件名。由你在电脑上选取文件，核对网站、文件名和大小后确认。</p>
      <p v-if="download || upload">
        {{ download && upload ? '上传和下载各限一份' : '每次限一份' }}，单份最多 64 MiB。仅支持通过检查的 PDF、DOCX、PPTX、XLSX 和 CSV。
        <template v-if="download">{{ interactive ? '请写下载按钮名称。' : '请写明要下载的文件名。' }}文件保存在本机下载目录的 Databuddy 文件夹，模型只接收有限摘录。</template>
      </p>
      <p v-if="hasForm && !interactive">请勿填写密码或验证码。支付和审批请本人办理。</p>
    </component>
    <template v-if="needsUrl">
      <label class="page">
        <span>{{ !hasForm && !download && !interactive ? '只读页面地址' : '指定页面地址' }}</span>
        <input v-model="draft.browserUrl" type="url" inputmode="url" :disabled="disabled" autocomplete="off"
          spellcheck="false" :placeholder="interactive ? 'https://example.com/#/projects/weekly' : 'https://example.com/report'" :aria-invalid="invalid"/>
      </label>
      <p v-if="invalid" class="warning" role="alert">
        <template v-if="!interactive && validBrowserPage(draft.browserUrl, true)">地址含 #/ 路径时，请勾选「操作动态网页」，或改用不含 # 的固定页面地址。</template>
        <template v-else>请填完整 HTTPS 地址，去掉账号、参数和特殊字符。{{ interactive ? '支持 #/projects/weekly 这样的路径。' : '固定页面地址不能带 #。' }}</template>
      </p>
      <p v-if="interactive">从此页开始，仅在同一网站内操作。需要登录时，请在本机助手浏览器登录并允许复用会话，回到此页，结束人工接管并保持打开。</p>
      <p v-else>浏览器权限仅适用于这个完整地址。需要登录时，请先在本机助手浏览器中登录并打开此页。</p>
    </template>
    <div v-if="example" class="example">
      <div class="heading">
        <strong>{{ single ? '协作任务' : '工单' }}写法 · 最多 16 步</strong>
        <button type="button" @click="copyExample">复制示例</button>
      </div>
      <p ref="exampleText" class="steps">{{ example }}</p>
      <p v-if="copied" role="status">{{ copied }}</p>
      <p>每行一步，按网页上的文字改写。不要填本机路径、脚本、密码或验证码。</p>
    </div>
  </div>
</template>

<style scoped>
.browser-actions, .page, .example { display: grid; grid-template-columns: minmax(0,1fr); gap: 8px; }
summary { cursor: pointer; padding-block: 8px; min-height: 36px; }
p { margin: 0; }
p + p, .example { margin-top: 8px; }
.choices { display: flex; flex-wrap: wrap; gap: 0 8px; margin-block: 8px; }
.choices label { display: flex; flex: 1 1 max(122px, 48%); min-width: 0; align-items: center; gap: 8px; min-height: 36px; cursor: pointer; }
.choices input { margin: 0; width: 16px; height: 16px; }
.page input { min-width: 0; width: 100%; min-height: 36px; padding: 6px 8px; border: 1px solid var(--line); border-radius: 6px; font: inherit; box-sizing: border-box; }
.warning { color: #834509; }
.browser-actions > details:not([open]) ~ .example { display: none; }
.example { background: var(--surface-hover); border-left: 2px solid var(--el-color-primary, #165eb6); padding: 4px 12px 10px; }
.example p { margin: 0; }
.steps { white-space: pre-wrap; overflow-wrap: anywhere; user-select: all; color: var(--text-strong); }
.heading { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 0 8px; }
button { font: inherit; min-height: 36px; color: #165eb6; border: 0; cursor: pointer; background: transparent; padding: 0; }
:is(summary, input, button):focus-visible { outline: 2px solid var(--el-color-primary, #165eb6); outline-offset: 2px; }
</style>
