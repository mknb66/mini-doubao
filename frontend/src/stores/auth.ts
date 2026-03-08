import { defineStore } from 'pinia'
import { ref } from 'vue'

export interface UserInfo {
  id: number
  email?: string | null
  phone?: string | null
  username: string | null
  avatar: string | null
  role: string
  tokenBalance: number
  imageBalance: number
}

const TOKEN_KEY = 'mini_doubao_token'
const USER_KEY = 'mini_doubao_user'

function getStoredUser(): UserInfo | null {
  try {
    const raw = localStorage.getItem(USER_KEY)
    return raw ? JSON.parse(raw) : null
  } catch {
    return null
  }
}

export const useAuthStore = defineStore('auth', () => {
  const token = ref<string>(localStorage.getItem(TOKEN_KEY) ?? '')
  const user = ref<UserInfo | null>(getStoredUser())

  function setLogin(t: string, u: UserInfo) {
    token.value = t
    user.value = u
    localStorage.setItem(TOKEN_KEY, t)
    localStorage.setItem(USER_KEY, JSON.stringify(u))
  }

  function setUser(u: UserInfo) {
    user.value = u
    localStorage.setItem(USER_KEY, JSON.stringify(u))
  }

  function logout() {
    token.value = ''
    user.value = null
    localStorage.removeItem(TOKEN_KEY)
    localStorage.removeItem(USER_KEY)
  }

  const isLoggedIn = () => !!token.value

  return { token, user, setLogin, setUser, logout, isLoggedIn }
})
