<script setup lang="ts">
import { Database, Globe2, Plus, ChevronRight } from 'lucide-vue-next'
import type { WorkspaceResource } from '../api/client'
import BusinessConnectionsPanel from './BusinessConnectionsPanel.vue'

defineProps<{ projectId: string; connections: WorkspaceResource[] }>()
const emit = defineEmits<{ openResource: [resource: WorkspaceResource]; addData: [kind: 'database' | 'api'] }>()
</script>

<template>
  <section class="connection-workspace" aria-label="外部连接配置">
    <header class="connection-page-heading"><h1>外部连接</h1><p>管理当前项目使用的数据库、数据服务和业务接口。</p></header>
    <section class="connection-section" aria-label="数据连接">
      <header><h2>数据连接</h2><div class="connection-actions"><button type="button" @click="emit('addData', 'database')"><Plus :size="14"/> 数据库</button><button type="button" @click="emit('addData', 'api')"><Plus :size="14"/> API</button></div></header>
      <p v-if="!connections.length" class="connection-hint">尚无数据连接，可以添加数据库或 API 数据服务。</p>
      <button v-for="resource in connections" :key="resource.id" type="button" class="connection-resource" @click="emit('openResource', resource)">
        <component :is="resource.resourceType === 'DATABASE_CONNECTION' ? Database : Globe2" :size="18"/>
        <span><strong>{{ resource.name }}</strong><small>{{ resource.resourceType === 'DATABASE_CONNECTION' ? '数据库连接' : 'API 数据服务' }}</small></span>
        <ChevronRight :size="16"/>
      </button>
    </section>
    <section class="connection-section" aria-label="业务接口"><header><h2>业务接口</h2></header><BusinessConnectionsPanel :project-id="projectId"/></section>
  </section>
</template>

<style scoped>
.connection-workspace{max-width:1000px;margin:0 auto;padding:24px 28px;color:#344b65;box-sizing:border-box}
.connection-page-heading{padding-bottom:18px;border-bottom:1px solid #e5ebf2;margin-bottom:8px}.connection-page-heading h1{font-size:20px;font-weight:600;margin:0}.connection-page-heading p,.connection-hint{font-size:12px;line-height:1.7;color:#77899d;margin:8px 0}
.connection-section{padding:20px 0;border-bottom:1px solid #e5ebf2}.connection-section>header{display:flex;align-items:center;justify-content:space-between;gap:12px;flex-wrap:wrap}.connection-section h2{font-size:15px;font-weight:600;margin:0}.connection-actions{display:flex;gap:8px;flex-wrap:wrap}.connection-actions button{display:inline-flex;align-items:center;gap:4px;border:1px solid #dce5ef;background:#fff;border-radius:6px;padding:7px 10px;color:#236dcc;font:inherit;font-size:12px;cursor:pointer}.connection-actions button:hover,.connection-resource:hover{background:#f1f6fd}
.connection-resource{display:flex;align-items:center;gap:12px;width:100%;text-align:left;padding:13px 8px;border:0;border-bottom:1px solid #edf1f6;background:white;color:#557391;font:inherit;cursor:pointer}.connection-resource span{flex:1;min-width:0;overflow-wrap:anywhere}.connection-resource strong{font-weight:500;font-size:13px;color:#344b65;display:block}.connection-resource small{font-size:11px;color:#8797a8;display:block;margin-top:4px}.connection-resource:focus-visible,.connection-actions button:focus-visible{outline:2px solid #236dcc;outline-offset:2px}
@media(max-width:620px){.connection-workspace{padding:18px 14px}}
</style>
