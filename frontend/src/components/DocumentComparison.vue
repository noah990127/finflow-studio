<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { mergeDocument, mergedDraft, type Choice, type Difference } from '../domain/documentMerge'

const props = defineProps<{
  baseVersion:number; latestVersion:number; before?:string; local:string; server:string; readOnly:boolean
}>()
const emit=defineEmits<{apply:[draft:string];close:[]}>()
const title=ref<HTMLElement>()
const changed=computed(()=>props.baseVersion!==props.latestVersion && !props.readOnly)
const choices=ref<Choice[]>([])
const plan=computed(()=>mergeDocument(props.before,props.local,props.server))
const conflicts=computed(()=>plan.value.filter((item):item is Difference=>typeof item!=='string'))
const draft=computed(()=>mergedDraft(plan.value,choices.value))
const remaining=computed(()=>conflicts.value.filter(item=>!choices.value[item.index]).length)
const tooLarge=computed(()=>draft.value!==undefined && new Blob([draft.value]).size>2*1024*1024)
onMounted(()=>title.value?.focus())
</script>
<template>
  <section class="compare ux-surface" aria-label="文档版本对照">
    <h3 class="ux-section-title" ref="title" tabindex="-1">
      {{ changed?'服务器已有新版本':'版本对照' }} · 第 {{baseVersion}} 版 → 第 {{latestVersion}} 版
    </h3>
    <template v-if="changed">
      <p v-if="before===undefined" role="alert">读不到原版，无法定位差异。请对照两份全文，先下载草稿备份。</p>
      <p v-else-if="conflicts.length">只有存在分歧的段落需要你决定。相同内容和单方修改已保留。</p>
      <p v-else>没有冲突段落，已保留双方修改。请核对合并预览。</p>
      <fieldset v-for="item in conflicts" :key="item.index">
        <legend>分歧 {{item.index+1}} / {{conflicts.length}}</legend>
        <details v-if="item.before!==undefined"><summary>原稿第 {{baseVersion}} 版</summary><pre>{{item.before || '（原来没有这段）'}}</pre></details>
        <div class="pair">
          <label v-for="side in (['local','server'] as const)" :key="side">
            <span><input type="radio" :name="'choice-'+item.index" v-model="choices[item.index]" :value="side" />
              {{side==='local'?'保留本地段落':'保留服务器段落'}}</span>
            <pre>{{item[side] || '（已删除）'}}</pre>
          </label>
        </div>
      </fieldset>
      <details v-if="draft!==undefined" open><summary>合并预览</summary><pre aria-label="合并预览全文">{{draft || '（空文档）'}}</pre></details>
    </template>
    <details :open="!changed">
      <summary>对照两份全文</summary>
      <div class="pair">
        <div>{{readOnly?'引用版本':'本地草稿'}}<pre>{{local}}</pre></div>
        <div>服务器第 {{latestVersion}} 版<pre>{{server}}</pre></div>
      </div>
    </details>
    <p v-if="tooLarge && changed" role="alert">合并结果超过 2 MiB，请先精简本地草稿。</p>
    <footer>
      <button v-if="changed" type="button" class="primary" :disabled="draft===undefined || tooLarge"
        @click="draft!==undefined && !tooLarge && emit('apply',draft)">生成合并草稿</button>
      <button type="button" @click="emit('close')">{{changed?'返回本地草稿':'关闭对比'}}</button>
      <span v-if="changed" role="status">{{remaining?'还有 '+remaining+' 处待选择':'只更新本页内容，确认保存后才写入项目。'}}</span>
    </footer>
  </section>
</template>
<style scoped>
.compare{min-width:0;min-height:0;overflow:auto;flex:1;padding:16px;overflow-wrap:anywhere}
h3,p{margin:0 0 8px}
fieldset{margin:8px 0;min-width:0;border:1px solid var(--line,#d0d7de);padding:8px;border-radius:6px}
summary,label{cursor:pointer}
label span,summary{min-height:36px;line-height:36px}
label:has(:checked){color:var(--primary,#176a49)}
label:has(:checked) pre{box-shadow:inset 0 0 0 2px currentColor}
.pair{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:8px}
pre{background:#f4f7fa;padding:8px;white-space:pre-wrap;overflow-wrap:anywhere;max-height:35vh;overflow:auto;font:inherit;margin:0 0 8px}
footer{display:flex;align-items:center;gap:8px;flex-wrap:wrap;padding:8px 0}
button{min-height:36px;border:1px solid var(--line,#d0d7de);border-radius:6px;background:transparent;cursor:pointer;padding:4px 12px;font:inherit}
button.primary{color:white;background:#215fa3}
button:disabled{opacity:.5;cursor:default}
@container native-document (max-width:700px){.pair{grid-template-columns:minmax(0,1fr)}}
</style>
