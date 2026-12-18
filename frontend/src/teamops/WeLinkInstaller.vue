<script setup lang="ts">
import { computed } from 'vue'
import { Download } from 'lucide-vue-next'
import { packageGroups, type packageLinks } from './welink'

const props = defineProps<{ packages: ReturnType<typeof packageLinks> }>()
const groups = computed(() => packageGroups(props.packages, navigator.userAgent))
</script>

<template>
  <template v-if="packages.length">
    <div class="tf-row">
      <a v-for="item in groups.primary" :key="item.href" class="tf-btn" :href="item.href" download>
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
  <p v-if="groups.primary.some(item => 'installer' in item)">Windows x64 用户双击安装程序即可。已包含 Python 和独立浏览器，安装完成后按提示配对。</p>
  <p v-else-if="!packages.length">请从公司分发渠道获取桌面助手。Windows 安装程序可直接运行。</p>
  <p v-else>解压{{ packages.length ? '下载' : '公司分发' }}的桌面助手。Windows 双击 <code>Start.cmd</code>，macOS 和 Linux 在解压目录运行 <code>./Start.sh</code>。</p>
</template>

<style scoped>
a.tf-btn { text-decoration: none; }
</style>
