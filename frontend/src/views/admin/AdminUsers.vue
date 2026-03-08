<script setup lang="ts">
import { ref, onMounted, watch } from 'vue'
import request from '@/utils/request'
import { ElMessage } from 'element-plus'

interface UserRow {
  id: number
  phone: string
  username: string | null
  role: string
  status: number
  tokenBalance: number
  imageBalance: number
  totalTokenSpent: number
  createTime: string
}

const list = ref<UserRow[]>([])
const total = ref(0)
const page = ref(1)
const pageSize = ref(10)
const phoneSearch = ref('')
const loading = ref(false)

function load() {
  loading.value = true
  request
    .get('/api/admin/users', {
      params: { current: page.value, size: pageSize.value, phone: phoneSearch.value || undefined },
    })
    .then((res: any) => {
      if (res.code === 200 && res.data) {
        list.value = res.data.records || []
        total.value = res.data.total || 0
      }
    })
    .catch(() => {
      list.value = []
    })
    .finally(() => {
      loading.value = false
    })
}

function setStatus(userId: number, status: number) {
  request
    .post('/api/admin/users/status', { userId, status })
    .then((res: any) => {
      if (res.code === 200) {
        ElMessage.success(status === 1 ? '已启用' : '已禁用')
        load()
      } else {
        ElMessage.error(res.msg || '操作失败')
      }
    })
    .catch((e) => ElMessage.error(e?.message || '操作失败'))
}

onMounted(load)
watch([page, pageSize], load)
</script>

<template>
  <div class="admin-users">
    <h2 class="page-title">用户管理</h2>
    <el-card>
      <el-input
        v-model="phoneSearch"
        placeholder="按手机号搜索"
        clearable
        style="width: 200px; margin-bottom: 16px"
        @keyup.enter="load"
      />
      <el-button type="primary" style="margin-left: 8px" @click="load">查询</el-button>

      <el-table :data="list" v-loading="loading" stripe style="width: 100%; margin-top: 16px">
        <el-table-column prop="id" label="ID" width="80" />
        <el-table-column prop="phone" label="手机号" width="120" />
        <el-table-column prop="username" label="用户名" width="120" />
        <el-table-column prop="role" label="角色" width="80" />
        <el-table-column prop="tokenBalance" label="Token 余额" width="100" />
        <el-table-column prop="totalTokenSpent" label="累计消耗" width="100" />
        <el-table-column prop="status" label="状态" width="80">
          <template #default="{ row }">
            <el-tag :type="row.status === 1 ? 'success' : 'danger'">
              {{ row.status === 1 ? '正常' : '封禁' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="createTime" label="注册时间" />
        <el-table-column label="操作" width="140" fixed="right">
          <template #default="{ row }">
            <el-button
              v-if="row.status === 1"
              type="danger"
              size="small"
              link
              @click="setStatus(row.id, 0)"
            >
              禁用
            </el-button>
            <el-button
              v-else
              type="success"
              size="small"
              link
              @click="setStatus(row.id, 1)"
            >
              启用
            </el-button>
          </template>
        </el-table-column>
      </el-table>
      <el-pagination
        v-model:current-page="page"
        v-model:page-size="pageSize"
        :total="total"
        :page-sizes="[10, 20, 50]"
        layout="total, sizes, prev, pager, next"
        style="margin-top: 16px"
      />
    </el-card>
  </div>
</template>

<style scoped>
.page-title {
  margin-bottom: 20px;
  font-size: 20px;
}
</style>
