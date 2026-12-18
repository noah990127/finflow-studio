<script setup lang="ts">
import { computed } from 'vue'
import { Download } from 'lucide-vue-next'
import { packageGroups, type packageLinks } from './welink'

const props = defineProps<{ packages: ReturnType<typeof packageLinks> }>()
const groups = computed(() => packageGroups(props.packages, navigator.userAgent))
const lite = computed(() => groups.value.primary.some(item => item.target === 'windows-amd64-lite'))
const full = computed(() => groups.value.primary.some(item => item.target === 'windows-amd64' && 'installer' in item))
</script>

<template>
  <template v-if="packages.length">
    <div class="tf-row">
      <a v-for="item in groups.primary" :key="item.href" class="tf-btn" :class="{primary: item.target === 'windows-amd64-lite'}" :href="item.href" download>
        <Download :size="15"/>下载 {{ item.label }}
      </a>
    </div>
    <details v-if="groups.others.length">
      <summary>其他系统</summary>
      <div class="tf-row">
        <a v-for="item in groups.others" :key="item.href" class="tf-btn" :href="item.href" download>
          <Download :size="15"/>下载 {{ item.label }}
        </a>
      </div>
    </details>
    <details>
      <summary>核对安装包 SHA-256</summary>
      <p v-for="item in packages" :key="item.href">{{ item.label }} · <code>{{ item.sha256 }}</code></p>
    </details>
  </template>
  <p v-if="lite">已安装 Google Chrome，推荐轻量版。{{ full ? '没有 Chrome 或自检未通过，请选内置浏览器的完整版。' : '轻量版需要本机 Chrome 通过自检。' }}双击安装即可，无需配置 Python。</p>
  <p v-else-if="full">完整版已包含 Python 和独立浏览器，双击安装后按提示配对。</p>
  <p v-else-if="!packages.length">请从公司分发渠道获取桌面助手。Windows 安装程序可直接运行。</p>
  <p v-else>解压{{ packages.length ? '下载' : '公司分发' }}的桌面助手。Windows 双击 <code>Start.cmd</code>，macOS 和 Linux 在解压目录运行 <code>./Start.sh</code>。</p>
</template>

<style scoped>
a.tf-btn { text-decoration: none; }
</style>
