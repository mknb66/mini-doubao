<script setup lang="ts">
import { ref, onMounted } from 'vue'
import request from '@/utils/request'
import { useAuthStore } from '@/stores/auth'

const auth = useAuthStore()
const stats = ref<{ totalUsers?: number; totalTokenSpent?: number }>({})
const loading = ref(true)

onMounted(async () => {
  try {
    const res = await request.get('/api/admin/stats') as { code: number; data?: { totalUsers?: number; totalTokenSpent?: number } }
    if (res.code === 200 && res.data) stats.value = res.data
  } catch {
    stats.value = {}
  } finally {
    loading.value = false
  }
})
</script>

<template>
  <div class="dashboard">
    <h2 class="page-title">数据看板</h2>
    <el-row :gutter="20" v-loading="loading">
      <el-col :span="12">
        <el-card shadow="hover">
          <template #header>总用户数</template>
          <div class="stat-value">{{ stats.totalUsers ?? '-' }}</div>
        </el-card>
      </el-col>
      <el-col :span="12">
        <el-card shadow="hover">
          <template #header>全站累计消耗 Token</template>
          <div class="stat-value">{{ stats.totalTokenSpent ?? '-' }}</div>
        </el-card>
      </el-col>
    </el-row>
  </div>
</template>

<style scoped>
.page-title {
  margin-bottom: 20px;
  font-size: 20px;
}
.stat-value {
  font-size: 28px;
  font-weight: 600;
  color: #409eff;
}
</style>
