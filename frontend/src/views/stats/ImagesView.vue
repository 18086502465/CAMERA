<template>
  <div class="page images-page">
    <CameraImageRecords />
  </div>
</template>

<script setup>
import CameraImageRecords from '@/components/CameraImageRecords.vue'
</script>

<style scoped>
/* 宽度由 Layout 的 .cnt（max-width 1440）统一控制，这里不再叠加约束 */
.images-page { max-width: none; margin: 0; }
</style>