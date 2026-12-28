<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { browserActions, browserExample, changeGoalMode, dynamicBrowser, missingBrowserPermission, needsBrowserPage,
  validBrowserPage, type ToolGrant } from '../domain/crewBrowser'

const props = defineProps<{ disabled: boolean; single?: boolean; suggestedPage?: string }>()
const draft = defineModel<ToolGrant>({ required: true })
const selected = (key: string) => computed(() => draft.value.tools.includes(key))
const goal = selected('BROWSER_GOAL')
const interactive = selected('BROWSER_INTERACT')
const dynamic = computed(() => dynamicBrowser(draft.value.tools))
const hasForm = selected('BROWSER_FORM')
const download = selected('BROWSER_DOWNLOAD')
const upload = selected('BROWSER_UPLOAD')
const submit = selected('BROWSER_SUBMIT')
const needsUrl = computed(() => needsBrowserPage(draft.value.tools))
const invalid = computed(() => needsUrl.value && !validBrowserPage(draft.value.browserUrl, dynamic.value))
const extras = browserActions.filter(action => !['BROWSER_GOAL', 'BROWSER_INTERACT'].includes(action.key))
const advanced = [{ key: 'BROWSER', name: '读取指定页面' }, { key: 'BROWSER_INTERACT', name: '操作动态网页' }, ...extras]
const example = computed(() => browserExample(draft.value.tools))
const exampleText = ref<HTMLElement>()
const copied = ref('')

function chooseGoal(event: Event) {
  if (props.disabled) return
  draft.value = changeGoalMode(draft.value, (event.target as HTMLInputElement).checked, props.suggestedPage)
}
watch([hasForm, interactive, goal], () => {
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
    if (text === example.value) copied.value = '已复制示例。'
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
  <div class="browser-actions ux-surface">
    <label class="goal">
      <input type="checkbox" :checked="goal" :disabled="disabled" @change="chooseGoal"/>
      自主完成网页目标
    </label>
    <p v-if="goal">只需写明想要的结果。工作台模型会根据页面摘要和可用控件，在站内搜索、点击、翻页并调整操作。</p>
    <p v-if="goal && !single">请在工单中说明要查的网站或门户。只有涉及网页的任务才会使用本机浏览器。</p>
    <p v-else-if="!goal && needsUrl">改为自主完成会清除下方的网页授权。</p>

    <label v-if="needsUrl" class="page">
      <span>{{ goal ? '起始页面地址' : !hasForm && !download && !interactive ? '只读页面地址' : '指定页面地址' }}</span>
      <input v-model="draft.browserUrl" type="url" inputmode="url" :disabled="disabled" autocomplete="off"
        spellcheck="false" :placeholder="dynamic ? 'https://example.com/#/projects/weekly' : 'https://example.com/report'"
        :aria-invalid="invalid && !!draft.browserUrl"/>
    </label>
    <p v-if="invalid && !draft.browserUrl">请粘贴允许 AI 访问的 HTTPS 页面地址。</p>
    <p v-else-if="invalid" class="warning" role="alert">
      <template v-if="!dynamic && validBrowserPage(draft.browserUrl, true)">地址含 #/ 路径时，请勾选「操作动态网页」或「自主完成网页目标」。</template>
      <template v-else>请填完整 HTTPS 页面地址，去掉账号、参数和特殊字符。{{ dynamic ? '支持 #/projects/weekly 这样的路径。' : '固定页面地址不能带 #。' }}</template>
    </p>

    <component :is="goal ? 'div' : 'details'" :open="!goal && needsUrl">
      <summary v-if="!goal">高级选项 · 指定步骤或固定页面</summary>
      <p v-else>按需增加权限</p>
      <div class="choices">
        <label v-for="tool in goal ? extras : advanced" :key="tool.key">
          <input v-model="draft.tools" type="checkbox" :value="tool.key"
            :disabled="disabled || missingBrowserPermission(tool.key, draft.tools)"/>
          {{ tool.name }}
        </label>
      </div>
      <p v-if="interactive">按你指定的步骤点击、搜索或翻页。读取正文需另行授权。</p>
      <p v-else-if="!goal && hasForm">固定页面每行写一个字段，如「主题：每周总结」。</p>
      <p v-if="!goal && !interactive">上传需先允许操作动态网页。</p>
      <p v-if="!hasForm">要提交，请先允许填写表单。</p>
    </component>

    <p v-if="goal && hasForm">目标中写明的值可直接填入空字段。AI 根据页面内容拟写的值，或将覆盖已有内容的值，需先在本机弹窗确认。</p>
    <p v-if="(hasForm && dynamic) || upload || submit" class="warning">
      <template v-if="hasForm && dynamic">网站可能即时读取填写的内容。</template>
      <template v-if="upload"><template v-if="!goal">请写上传控件名。</template>上传时需在本机选取文件并确认。</template>
      <template v-if="submit">
        <template v-if="!goal">{{ interactive ? '请把「提交表单」写在最后一步。' : '请明确写出「提交表单」。' }}</template>
        提交前请在本机核对网站和字段并确认。
      </template>
    </p>
    <details v-if="download || upload">
      <summary>文件要求 · 单份最多 64 MiB</summary>
      <p>{{ download && upload ? '上传、下载分别限 10 份，每个方向合计最多 128 MiB。' : '最多 10 份，合计最多 128 MiB。' }}仅支持通过检查的 PDF、DOCX、PPTX、XLSX 和 CSV。</p>
      <p v-if="download">{{ goal ? '' : interactive ? '请写下载按钮名称。' : '请写明要下载的文件名。' }}文件保存在本机下载目录的 Databuddy 文件夹，模型只接收有限摘录。</p>
    </details>
    <details v-if="needsUrl">
      <summary>网站需要登录时怎么办</summary>
      <p>在本机助手浏览器中打开此页，允许复用网站会话。本人登录后回到此页，结束人工接管并保持打开。请勿在任务中填写密码、验证码或本机路径。</p>
    </details>
    <div v-if="example" class="example">
      <div class="heading">
        <strong>{{ goal ? '目标示例' : '指定步骤示例' }}</strong>
        <button type="button" @click="copyExample">复制示例</button>
      </div>
      <p ref="exampleText" class="steps">{{ example }}</p>
      <p v-if="copied" role="status">{{ copied }}</p>
      <p v-if="!goal">每行一步，按网页上的文字改写。</p>
    </div>
  </div>
</template>

<style scoped>
.browser-actions, .page, .example { display: grid; grid-template-columns: minmax(0,1fr); gap: 8px; overflow-wrap: anywhere; }
summary { cursor: pointer; padding-block: 8px; min-height: 36px; }
p { margin: 0; }
details p + p { margin-top: 8px; }
.choices { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(132px,100%),1fr)); gap: 0 8px; }
.choices label, .goal { display: flex; min-width: 0; align-items: center; gap: 8px; min-height: 36px; cursor: pointer; }
input[type="checkbox"] { margin: 0; width: 16px; height: 16px; flex-shrink: 0; }
.page input { min-width: 0; width: 100%; min-height: 36px; padding: 6px 8px; border: 1px solid var(--line); border-radius: 6px; font: inherit; box-sizing: border-box; }
.warning { color: var(--el-color-warning-dark-2, #834509); }
.example { background: var(--surface-hover); border-left: 2px solid var(--el-color-primary, #165eb6); padding: 4px 12px 10px; }
.example p { margin: 0; }
.steps { white-space: pre-wrap; user-select: all; color: var(--text-strong); }
.heading { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 0 8px; }
button { font: inherit; min-height: 36px; color: var(--el-color-primary, #165eb6); border: 0; cursor: pointer; background: transparent; padding: 0; }
:is(summary, input, button):focus-visible { outline: 2px solid var(--el-color-primary, #165eb6); outline-offset: 2px; }
</style>
