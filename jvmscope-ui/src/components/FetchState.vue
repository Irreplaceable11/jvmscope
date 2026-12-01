<script setup lang="ts">
defineProps<{ error?: string; busy?: boolean; empty?: boolean; label?: string }>()
defineEmits<{ retry: [] }>()
</script>
<template>
  <div v-if="error" class="feedback error" role="alert">
    {{ error }} <button class="link-btn" @click="$emit('retry')">重试</button>
  </div>
  <div v-else-if="busy" class="feedback" role="status">正在读取数据…</div>
  <div v-else-if="empty" class="feedback">{{ label || '所选时间范围内暂无数据' }}</div>
  <slot v-else />
</template>
