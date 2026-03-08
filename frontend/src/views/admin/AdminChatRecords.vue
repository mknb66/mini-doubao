<script setup lang="ts">
import { ref, onMounted, watch } from 'vue'
import request from '@/utils/request'

interface ChatRecord {
  id: number
  sessionId: number
  userId: number
  phone: string | null
  username: string | null
  sessionTitle: string | null
  role: string
  content: string | null
  reasoningContent: string | null
  tokenUsage: number
  createTime: string
}

const list = ref<ChatRecord[]>([])
const total = ref(0)
const page = ref(1)
const pageSize = ref(20)
const loading = ref(false)

const phone = ref('')
const userId = ref<string>('')
const sessionId = ref<string>('')
const keyword = ref('')

function load() {
  loading.value = true
  request
    .get('/api/admin/chat-records', {
      params: {
        current: page.value,
        size: pageSize.value,
        phone: phone.value || undefined,
        userId: userId.value || undefined,
        sessionId: sessionId.value || undefined,
        keyword: keyword.value || undefined,
      },
    })
    .then((res: any) => {
      if (res.code === 200 && res.data) {
        list.value = res.data.records || []
        total.value = res.data.total || 0
      } else {
        list.value = []
        total.value = 0
      }
    })
    .catch(() => {
      list.value = []
      total.value = 0
    })
    .finally(() => {
      loading.value = false
    })
}

function onSearch() {
  page.value = 1
  load()
}

onMounted(load)
watch([page, pageSize], load)
</script>

<template>
  <div class="admin-chat-records">
    <h2 class="page-title">对话中心</h2>

    <el-card class="filter-card">
      <div class="filters">
        <el-input v-model="phone" clearable placeholder="手机号" style="width: 160px" @keyup.enter="onSearch" />
        <el-input v-model="userId" clearable placeholder="用户ID" style="width: 140px" @keyup.enter="onSearch" />
        <el-input v-model="sessionId" clearable placeholder="会话ID" style="width: 140px" @keyup.enter="onSearch" />
        <el-input v-model="keyword" clearable placeholder="关键词（内容/思考）" style="width: 220px" @keyup.enter="onSearch" />
        <el-button type="primary" @click="onSearch">查询</el-button>
      </div>
    </el-card>

    <el-card>
      <el-table :data="list" v-loading="loading" stripe style="width: 100%">
        <el-table-column prop="id" label="消息ID" width="90" />
        <el-table-column prop="createTime" label="时间" width="170" />
        <el-table-column prop="userId" label="用户ID" width="90" />
        <el-table-column prop="phone" label="手机号" width="130" />
        <el-table-column prop="username" label="用户名" width="120" />
        <el-table-column prop="sessionId" label="会话ID" width="90" />
        <el-table-column prop="sessionTitle" label="会话标题" width="160" show-overflow-tooltip />
        <el-table-column prop="role" label="角色" width="90" />
        <el-table-column prop="tokenUsage" label="Token" width="80" />
        <el-table-column label="正文内容" min-width="280" show-overflow-tooltip>
          <template #default="{ row }">{{ row.content || '-' }}</template>
        </el-table-column>
        <el-table-column label="思考内容" min-width="280" show-overflow-tooltip>
          <template #default="{ row }">{{ row.reasoningContent || '-' }}</template>
        </el-table-column>
      </el-table>

      <el-pagination
        v-model:current-page="page"
        v-model:page-size="pageSize"
        :total="total"
        :page-sizes="[20, 50, 100]"
        layout="total, sizes, prev, pager, next"
        style="margin-top: 16px"
      />
    </el-card>
  </div>
</template>

<style scoped>
.page-title {
  margin-bottom: 16px;
  font-size: 20px;
}

.filter-card {
  margin-bottom: 12px;
}

.filters {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
}
</style>
