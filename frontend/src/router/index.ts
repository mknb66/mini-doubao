import { createRouter, createWebHistory } from 'vue-router'
import Layout from '@/views/Layout.vue'
import { useAuthStore } from '@/stores/auth'

const router = createRouter({
  history: createWebHistory(import.meta.env.BASE_URL),
  routes: [
    {
      path: '/login',
      name: 'Login',
      component: () => import('@/views/Login.vue'),
      meta: { title: '登录', public: true },
    },
    {
      path: '/',
      component: Layout,
      children: [
        {
          path: '',
          name: 'Chat',
          component: () => import('@/views/Chat.vue'),
          meta: { title: '对话', public: true },
        },
        {
          path: 'test',
          name: 'TestChat',
          component: () => import('@/views/TestChat.vue'),
          meta: { title: '豆包连通性测试', public: true },
        },
      ],
    },
    {
      path: '/admin',
      component: () => import('@/views/admin/AdminLayout.vue'),
      meta: { requiresAuth: true, requiresAdmin: true, title: '管理端' },
      children: [
        {
          path: '',
          name: 'AdminDashboard',
          component: () => import('@/views/admin/AdminDashboard.vue'),
          meta: { title: '数据看板' },
        },
        {
          path: 'users',
          name: 'AdminUsers',
          component: () => import('@/views/admin/AdminUsers.vue'),
          meta: { title: '用户管理' },
        },
        {
          path: 'config',
          name: 'AdminConfig',
          component: () => import('@/views/admin/AdminConfig.vue'),
          meta: { title: '配置中心' },
        },
        {
          path: 'chat-records',
          name: 'AdminChatRecords',
          component: () => import('@/views/admin/AdminChatRecords.vue'),
          meta: { title: '对话中心' },
        },
      ],
    },
  ],
})

router.beforeEach((to, _from, next) => {
  if (to.meta.title) {
    document.title = `${to.meta.title} - Mini-Doubao`
  }

  const auth = useAuthStore()

  if (to.meta.public) {
    if (auth.isLoggedIn() && to.name === 'Login') {
      next('/')
    } else {
      next()
    }
    return
  }

  if (to.meta.requiresAuth && !auth.isLoggedIn()) {
    next({ name: 'Login', query: { redirect: to.fullPath } })
    return
  }

  if (to.meta.requiresAdmin && auth.user?.role !== 'ADMIN') {
    next('/')
    return
  }

  next()
})

export default router
