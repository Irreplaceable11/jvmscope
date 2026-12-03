<script setup lang="ts">
import type { CallNode } from '../model'
import { ref } from 'vue'
import { ms, num } from '../shared'
defineProps<{ nodes: CallNode[] }>()
const expanded = ref(new Set<number>())
function toggle(id: number, event: Event) {
  if ((event.currentTarget as HTMLDetailsElement).open) expanded.value.add(id)
  else expanded.value.delete(id)
}
function duration(value: number) {
  return value > 0 && value < 1 ? num(value * 1000, 2) + ' µs' : ms(value)
}
</script>
<template>
  <ul class="method-branch">
    <li v-for="node in nodes" :key="node.id">
      <component :is="node.children.length ? 'details' : 'div'" @toggle="toggle(node.id, $event)">
        <component :is="node.children.length ? 'summary' : 'div'" class="call">
          <code :title="node.method + node.descriptor">{{ node.method }}</code>
          <span>{{ duration(node.durationMs) }}</span>
          <small v-if="node.failed" class="error">异常退出</small>
          <small v-if="node.incomplete">截至请求结束</small>
        </component>
        <MethodBranch v-if="expanded.has(node.id)" :nodes="node.children" />
      </component>
    </li>
  </ul>
</template>
<style scoped>
.method-branch { list-style: none; padding: 0; margin: 0; }
.method-branch .method-branch { margin-left: 1rem; border-left: 1px solid #cad3d9; padding-left: .65rem; }
.call { padding: .35rem 0; overflow-wrap: anywhere; }
summary.call { cursor: pointer; }
.call span, .call small { margin-left: .6rem; white-space: nowrap; }
</style>
