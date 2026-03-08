<script setup lang="ts">
import { RouterView, useRouter } from 'vue-router'

const router = useRouter()
function go(path: string) {
  router.push(path)
}
</script>

<template>
  <el-container class="admin-layout">
    <el-aside width="220px" class="admin-aside">
      <div class="aside-title">管理端</div>
      <el-menu class="admin-menu" router active-text-color="#409eff" background-color="#304156" text-color="#bfcbd9">
        <el-menu-item index="/admin">数据看板</el-menu-item>
        <el-menu-item index="/admin/users">用户管理</el-menu-item>
        <el-menu-item index="/admin/chat-records">对话中心</el-menu-item>
        <el-menu-item index="/admin/config">配置中心</el-menu-item>
      </el-menu>
      <div class="back-app">
        <el-button text type="primary" @click="go('/')">返回应用</el-button>
      </div>
    </el-aside>
    <el-main class="admin-main">
      <RouterView />
    </el-main>
  </el-container>
</template>

<style scoped>
.admin-layout {
  height: 100vh;
  width: 100%;
  overflow: hidden;
}

.admin-aside {
  background-color: #304156;
  display: flex;
  flex-direction: column;
  height: 100%;
}

.admin-menu {
  flex: 1;
  border-right: none;
  overflow: auto;
}

.aside-title {
  height: 56px;
  line-height: 56px;
  text-align: center;
  font-size: 18px;
  font-weight: 600;
  color: #fff;
  background-color: #263445;
  flex: none;
}

.back-app {
  padding: 16px;
  border-top: 1px solid #3a4a5e;
  flex: none;
}

.admin-main {
  background: #f0f2f5;
  padding: 20px;
  overflow: auto;
  height: 100%;
  box-sizing: border-box;
}
</style>
