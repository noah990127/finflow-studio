<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { ExternalLink } from 'lucide-vue-next'
import { request } from '../api/client'

const actions = [
  ['wetask', '管理 WeTask 授权'],
  ['outlook', '管理 Outlook 授权'],
  ['welinkHelp', 'WeLink 本机助手帮助'],
] as const
const props = defineProps<{ only?: typeof actions[number][0] }>()
const links = ref<{ title: string; href: string; host: string }[]>([])
const error = ref(false)
async function load() {
  error.value = false
  try {
    const urls = await request<Record<string, string>>('/api/auth/company-portals')
    links.value = actions.flatMap(([key, title]) => {
      if ((props.only && key !== props.only) || !urls?.[key]) return []
      const u = new URL(urls[key])
      if (u.protocol !== 'https:' || u.username || u.password || u.search || u.hash) return []
      return [{ title, href: u.href, host: u.host }]
    })
  } catch (e) {
    // An older API has no portal configuration.
    error.value = (e as {status?: number}).status !== 404
  }
}
onMounted(load)
</script>

<template>
  <section v-if="links.length || error" class="portals" aria-label="企业服务">
    <h3 v-if="!only" class="ux-section-title">企业服务</h3>
    <div v-if="error" role="alert">暂时无法读取企业入口。<button type="button" class="text-button" @click="load">重试</button></div>
    <template v-else>
      <a v-for="item in links" :key="item.title" :href="item.href" target="_blank"
        rel="noopener noreferrer" referrerpolicy="no-referrer">
        <strong>{{ item.title }} <ExternalLink :size="13" aria-hidden="true"/></strong>
        <span>{{ item.host }}</span>
      </a>
      <p v-if="!only">在新窗口打开公司页面。授权状态请在对应服务中核实。</p>
    </template>
  </section>
</template>

<style scoped>
.portals { margin-top: 16px; font-size: 14px; }
h3 { font-size: 16px; margin: 0 0 8px; }
a { display: flex; align-items: center; flex-wrap: wrap; gap: 4px 8px; padding: 6px 0;
  min-height: 36px; color: #1857aa; text-decoration: none; overflow-wrap: anywhere; }
a:hover strong, a:focus-visible strong { text-decoration: underline; }
span, p { color: #52627a; font-size: 12px; line-height: 1.6; }
p { margin: 4px 0 0; }
</style>
