<script setup lang="ts">
import { ref } from 'vue'
import { ElMessage } from 'element-plus'
import request from '@/utils/request'

const loading = ref(false)
const backendStatus = ref<string>('')

interface HealthRes {
  code: number
  msg: string
  data: string
}

async function checkBackend() {
  loading.value = true
  backendStatus.value = ''
  try {
    const res = await request.get('/api/health') as HealthRes
    if (res.code === 200 && res.data) {
      backendStatus.value = res.data
      ElMessage.success('后端连接正常')
    } else {
      ElMessage.warning(res.msg || '未知响应')
    }
  } catch (e) {
    const msg = e instanceof Error ? e.message : '请求失败'
    ElMessage.error(msg)
    backendStatus.value = '连接失败'
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <div class="home">
    <h1 class="text-xl font-semibold mb-4">首页</h1>
    <el-card class="box-card">
      <el-button type="primary" :loading="loading" @click="checkBackend">
        检查后端状态
      </el-button>
      <p v-if="backendStatus" class="mt-4 text-gray-600">
        后端返回：<strong>{{ backendStatus }}</strong>
      </p>
    </el-card>
  </div>
</template>

<style scoped>
.home {
  max-width: 600px;
}
</style>
