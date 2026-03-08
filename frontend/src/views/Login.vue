<script setup lang="ts">
import { ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import request from '@/utils/request'
import { useAuthStore } from '@/stores/auth'

const isRegister = ref(false)
const phone = ref('')
const password = ref('')
const username = ref('')
const loading = ref(false)
const router = useRouter()
const authStore = useAuthStore()

async function doSubmit() {
  const p = phone.value.trim()
  if (!p) {
    ElMessage.warning('请输入手机号')
    return
  }
  if (!password.value) {
    ElMessage.warning('请输入密码')
    return
  }
  if (isRegister.value && !username.value.trim()) {
    ElMessage.warning('请设置用户名')
    return
  }
  if (password.value.length < 6) {
    ElMessage.warning('密码至少 6 位')
    return
  }

  loading.value = true
  try {
    const url = isRegister.value ? '/api/auth/register' : '/api/auth/login'
    const body = isRegister.value
      ? { phone: p, password: password.value, username: username.value.trim() }
      : { phone: p, password: password.value }
    const res = await request.post(url, body) as { code: number; msg?: string; data?: { token: string; user: import('@/stores/auth').UserInfo } }
    if (res.code === 200 && res.data) {
      authStore.setLogin(res.data.token, res.data.user)
      ElMessage.success(isRegister.value ? '注册成功' : '登录成功')
      const redirect = (router.currentRoute.value.query.redirect as string) || '/'
      router.replace(redirect)
    } else {
      ElMessage.error(res.msg || '操作失败')
    }
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '操作失败')
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <div class="login-page">
    <div class="login-card">
      <h1>Mini-Doubao</h1>
      <el-radio-group v-model="isRegister" class="mode-switch">
        <el-radio-button :value="false">登录</el-radio-button>
        <el-radio-button :value="true">注册</el-radio-button>
      </el-radio-group>
      <p class="tip">{{ isRegister ? '注册即送 Token 与生图额度' : '账号（手机号）+ 密码登录' }}</p>

      <el-input
        v-model="phone"
        placeholder="手机号"
        size="large"
        maxlength="11"
        clearable
        class="input-field"
      />
      <el-input
        v-model="password"
        type="password"
        placeholder="密码（至少 6 位）"
        size="large"
        show-password
        clearable
        class="input-field"
        @keyup.enter="doSubmit"
      />
      <el-input
        v-if="isRegister"
        v-model="username"
        placeholder="用户名（自己设置）"
        size="large"
        clearable
        class="input-field"
      />
      <el-button type="primary" size="large" :loading="loading" class="btn-submit" @click="doSubmit">
        {{ isRegister ? '注册' : '登录' }}
      </el-button>
    </div>
  </div>
</template>

<style scoped>
.login-page {
  min-height: 100vh;
  display: flex;
  align-items: center;
  justify-content: center;
  background: linear-gradient(135deg, #1a1a2e 0%, #16213e 100%);
}
.login-card {
  width: 360px;
  padding: 40px;
  background: #fff;
  border-radius: 12px;
  box-shadow: 0 8px 32px rgba(0, 0, 0, 0.2);
}
.login-card h1 {
  text-align: center;
  margin-bottom: 16px;
  font-size: 24px;
}
.mode-switch {
  width: 100%;
  margin-bottom: 12px;
}
.mode-switch :deep(.el-radio-button__inner) {
  width: 50%;
}
.tip {
  color: #666;
  font-size: 12px;
  text-align: center;
  margin-bottom: 20px;
}
.input-field {
  margin-bottom: 12px;
}
.btn-submit {
  width: 100%;
  margin-top: 8px;
}
</style>
