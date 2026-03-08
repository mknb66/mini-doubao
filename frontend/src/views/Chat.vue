<script setup lang="ts">
import { ref, computed, onMounted, onUnmounted, nextTick, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import request from '@/utils/request'
import { useAuthStore } from '@/stores/auth'
import { useRouter } from 'vue-router'
import MarkdownIt from 'markdown-it'

const md = new MarkdownIt({
  linkify: true,
  breaks: true
})

interface ChatMessage {
  id: number
  sessionId: number
  role: string
  content: string | null
  reasoningContent: string | null
  multimodalData?: string | null
  extraInfo?: string | null
  tokenUsage: number
  createTime: string
  localKey?: string
}

interface RagExtraInfo {
  rag?: {
    enabled?: boolean
    chunkIds?: number[]
  }
}

interface ChatSession {
  id: number
  title: string
  type: string
  isPinned: number
  isDeleted: number
  createTime: string
  updateTime: string
}

interface KnowledgeFile {
  id: number
  userId: number
  sessionId: number | null
  fileName: string
  fileUrl: string
  status: number
  errorMsg: string | null
  createTime: string
}

interface ImageItem {
  type?: string
  url?: string
}

const messages = ref<ChatMessage[]>([])
const inputText = ref('')
const sending = ref(false)
const loading = ref(true)
const auth = useAuthStore()
const router = useRouter()
const agentMode = ref(false)
const deepThinking = ref(true)

const isAdmin = computed(() => (auth.user?.role || '').toUpperCase() === 'ADMIN')

const suggestedQuestions = [
  '为什么海带中间有一个洞？',
  '写一份结构严谨的工作周报',
  '如何去除水壶里的水垢？',
  '帮我写一篇吸睛的公众号文章',
  '给我一个 Java 面试自我介绍模板',
  '帮我制定一周健身饮食计划'
]

const reasoningExpanded = ref<Record<string, boolean>>({})

const msgListRef = ref<HTMLElement | null>(null)
const autoScrollEnabled = ref(true)
const imagePreviewUrls = ref<string[]>([])
const imagePreviewIndex = ref(0)
const imagePreviewVisible = ref(false)

function scrollToBottom(force = false) {
  if (!force && !autoScrollEnabled.value) return
  const el = msgListRef.value
  if (!el) return
  el.scrollTop = el.scrollHeight
}

function handleMsgListScroll() {
  const el = msgListRef.value
  if (!el) return
  const distanceToBottom = el.scrollHeight - el.scrollTop - el.clientHeight
  autoScrollEnabled.value = distanceToBottom < 80
}

function previewImages(urls: string[], index: number) {
  if (!urls.length) return
  imagePreviewUrls.value = urls
  imagePreviewIndex.value = index
  imagePreviewVisible.value = true
}

// 聊天图片
const chatImageInputRef = ref<HTMLInputElement | null>(null)
const chatImageUploading = ref(false)
const pendingImageUrls = ref<string[]>([])

function useSuggestion(q: string) {
  inputText.value = q
}

function reasoningKey(msg: ChatMessage, index: number) {
  return `${msg.id || 0}-${index}`
}

function isReasoningExpanded(msg: ChatMessage, index: number) {
  return !!reasoningExpanded.value[reasoningKey(msg, index)]
}

function toggleReasoning(msg: ChatMessage, index: number) {
  const key = reasoningKey(msg, index)
  reasoningExpanded.value[key] = !reasoningExpanded.value[key]
}

function parseAssistantSections(msg: ChatMessage) {
  const originalReasoning = (msg.reasoningContent || '').trim()
  const originalContent = (msg.content || '').trim()

  let reasoning = originalReasoning
  let content = originalContent

  const summaryRegex = /(#+\s*)?思考(摘要|简要)\s*[:：]?/i
  const finalRegex = /(#+\s*)?最终答案\s*[:：]?/i

  const summaryMatch = originalContent.match(summaryRegex)
  const finalMatch = originalContent.match(finalRegex)

  if (summaryMatch && summaryMatch.index != null) {
    const sIdx = summaryMatch.index
    const sStart = sIdx + summaryMatch[0].length

    if (finalMatch && finalMatch.index != null && finalMatch.index > sIdx) {
      const fIdx = finalMatch.index
      const summaryPart = originalContent.slice(sStart, fIdx).trim()
      const answerPart = originalContent.slice(fIdx + finalMatch[0].length).trim()

      if (summaryPart) reasoning = [reasoning, summaryPart].filter(Boolean).join('\n\n')
      content = answerPart || content
    } else {
      const summaryPart = originalContent.slice(sStart).trim()
      if (summaryPart) reasoning = [reasoning, summaryPart].filter(Boolean).join('\n\n')
      content = ''
    }
  } else if (finalMatch && finalMatch.index != null) {
    const fIdx = finalMatch.index
    const before = originalContent.slice(0, fIdx).trim()
    const after = originalContent.slice(fIdx + finalMatch[0].length).trim()

    if (before) reasoning = [reasoning, before].filter(Boolean).join('\n\n')
    content = after || content
  }

  reasoning = reasoning
    .replace(/(#+\s*)?思考(摘要|简要)\s*[:：]?/gi, '')
    .replace(/(#+\s*)?最终答案\s*[:：]?/gi, '')
    .trim()

  content = content
    .replace(/(#+\s*)?思考(摘要|简要)\s*[:：]?/gi, '')
    .replace(/(#+\s*)?最终答案\s*[:：]?/gi, '')
    .trim()

  return { reasoning, content }
}

function displayedReasoning(msg: ChatMessage) {
  return parseAssistantSections(msg).reasoning
}

function displayedContent(msg: ChatMessage, index: number) {
  if (msg.role !== 'assistant') {
    return msg.content || (sending.value && index === messages.value.length - 1 ? '思考中…' : '')
  }
  const c = parseAssistantSections(msg).content
  return c || (sending.value && index === messages.value.length - 1 ? '思考中…' : '')
}

function parseMessageImages(msg: ChatMessage): string[] {
  if (!msg.multimodalData) return []
  try {
    const arr = JSON.parse(msg.multimodalData) as ImageItem[]
    if (!Array.isArray(arr)) return []
    return arr
      .map((it) => (it?.url || '').trim())
      .filter((u) => !!u)
  } catch {
    return []
  }
}

function triggerChatImageUpload() {
  if (!auth.isLoggedIn()) {
    ElMessage.warning('请先登录')
    return
  }
  if (!currentSessionId.value) {
    ElMessage.warning('请先选择会话')
    return
  }
  chatImageInputRef.value?.click()
}

async function onChatImageChange(event: Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  if (!file || !currentSessionId.value) return

  if (!file.type.startsWith('image/')) {
    ElMessage.warning('仅支持图片文件')
    input.value = ''
    return
  }

  try {
    chatImageUploading.value = true
    const form = new FormData()
    form.append('file', file)
    form.append('sessionId', String(currentSessionId.value))

    const res = await request.post('/api/chat/upload-image', form, {
      headers: { 'Content-Type': 'multipart/form-data' },
    }) as { code: number; msg?: string; data?: { url?: string } }

    if (res.code === 200 && res.data?.url) {
      pendingImageUrls.value.push(res.data.url)
      ElMessage.success('图片已上传')
    } else {
      ElMessage.error(res.msg || '图片上传失败')
    }
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '图片上传失败')
  } finally {
    chatImageUploading.value = false
    input.value = ''
  }
}

function removePendingImage(index: number) {
  pendingImageUrls.value.splice(index, 1)
}

const loginDialogVisible = ref(false)
const loginLoading = ref(false)
const isRegisterMode = ref(false)
const isResetMode = ref(false)
const loginEmail = ref('')
const loginPassword = ref('')
const loginUsername = ref('')
const registerEmailCode = ref('')
const resetEmailCode = ref('')
const emailCodeSending = ref(false)
const emailCodeCountdown = ref(0)
let emailCodeTimer: number | null = null

function goLogin() {
  loginDialogVisible.value = true
}

function goAdmin() {
  router.push('/admin')
}

function logout() {
  stopFileStatusPolling()
  auth.logout()
  messages.value = []
  sessions.value = []
  currentSessionId.value = null
  knowledgeFiles.value = []
  chunkFileNameMap.value = {}
  reasoningExpanded.value = {}
  pendingImageUrls.value = []
  inputText.value = ''
  loading.value = false
  router.push('/')
}

function clearEmailCodeTimer() {
  if (emailCodeTimer != null) {
    window.clearInterval(emailCodeTimer)
    emailCodeTimer = null
  }
}

function startEmailCodeCountdown(seconds: number) {
  clearEmailCodeTimer()
  emailCodeCountdown.value = seconds
  emailCodeTimer = window.setInterval(() => {
    emailCodeCountdown.value -= 1
    if (emailCodeCountdown.value <= 0) {
      emailCodeCountdown.value = 0
      clearEmailCodeTimer()
    }
  }, 1000)
}

async function sendRegisterCode() {
  const email = loginEmail.value.trim()
  if (!email) {
    ElMessage.warning('请输入邮箱')
    return
  }
  if (emailCodeCountdown.value > 0 || emailCodeSending.value) return

  emailCodeSending.value = true
  try {
    const url = isResetMode.value ? '/api/auth/email/reset/send-code' : '/api/auth/email/register/send-code'
    const res = await request.post(url, { email }) as {
      code: number
      msg?: string
      data?: { expireMinutes?: number; debugCode?: string }
    }
    if (res.code === 200) {
      startEmailCodeCountdown(30)
      ElMessage.success(res.data?.debugCode ? `验证码已发送（调试码：${res.data.debugCode}）` : '验证码已发送到邮箱')
    } else {
      ElMessage.error(res.msg || '验证码发送失败')
    }
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '验证码发送失败')
  } finally {
    emailCodeSending.value = false
  }
}

async function submitLogin() {
  const email = loginEmail.value.trim()
  if (!email) {
    ElMessage.warning('请输入邮箱')
    return
  }
  if (!loginPassword.value) {
    ElMessage.warning('请输入密码')
    return
  }
  if (loginPassword.value.length < 6) {
    ElMessage.warning('密码至少 6 位')
    return
  }

  if (isRegisterMode.value) {
    if (!registerEmailCode.value.trim()) {
      ElMessage.warning('请输入邮箱验证码')
      return
    }
    if (!loginUsername.value.trim()) {
      ElMessage.warning('请设置用户名')
      return
    }
  }

  if (isResetMode.value) {
    if (!resetEmailCode.value.trim()) {
      ElMessage.warning('请输入邮箱验证码')
      return
    }
  }

  loginLoading.value = true
  try {
    if (isResetMode.value) {
      const resetRes = await request.post('/api/auth/password/reset', {
        email,
        emailCode: resetEmailCode.value.trim(),
        newPassword: loginPassword.value,
      }) as { code: number; msg?: string }

      if (resetRes.code === 200) {
        ElMessage.success('密码重置成功，请使用新密码登录')
        isResetMode.value = false
        resetEmailCode.value = ''
      } else {
        ElMessage.error(resetRes.msg || '重置失败')
      }
      return
    }

    const url = isRegisterMode.value ? '/api/auth/register' : '/api/auth/login'
    const body = isRegisterMode.value
      ? { email, emailCode: registerEmailCode.value.trim(), password: loginPassword.value, username: loginUsername.value.trim() }
      : { email, password: loginPassword.value }
    const res = await request.post(url, body) as { code: number; msg?: string; data?: { token: string; user: import('@/stores/auth').UserInfo } }
    if (res.code === 200 && res.data) {
      auth.setLogin(res.data.token, res.data.user)
      ElMessage.success(isRegisterMode.value ? '注册成功' : '登录成功')
      loginDialogVisible.value = false
      registerEmailCode.value = ''
      resetEmailCode.value = ''
      await loadMessages()
      await refreshUser()
    } else {
      ElMessage.error(res.msg || '操作失败')
    }
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '操作失败')
  } finally {
    loginLoading.value = false
  }
}

const sessions = ref<ChatSession[]>([])
const currentSessionId = ref<number | null>(null)

const knowledgeFiles = ref<KnowledgeFile[]>([])
const uploading = ref(false)
const fileInputRef = ref<HTMLInputElement | null>(null)
const fileStatusTimer = ref<number | null>(null)
const onlyFailedFiles = ref(false)
const chunkFileNameMap = ref<Record<number, string>>({})

const sortedKnowledgeFiles = computed(() => {
  const base = onlyFailedFiles.value ? knowledgeFiles.value.filter((f) => f.status === -1) : knowledgeFiles.value
  return [...base].sort((a, b) => {
    const rank = (s: number) => (s === 0 ? 0 : s === -1 ? 1 : 2)
    const rs = rank(a.status) - rank(b.status)
    if (rs !== 0) return rs
    return (b.id || 0) - (a.id || 0)
  })
})

const fileSummary = computed(() => {
  const total = knowledgeFiles.value.length
  const parsing = knowledgeFiles.value.filter((f) => f.status === 0).length
  const success = knowledgeFiles.value.filter((f) => f.status === 1).length
  const failed = knowledgeFiles.value.filter((f) => f.status === -1).length
  return { total, parsing, success, failed }
})

function fileStatusText(status: number) {
  if (status === 1) return '已完成'
  if (status === -1) return '失败'
  return '解析中'
}

function parseExtraInfo(raw?: string | null): RagExtraInfo | null {
  if (!raw) return null
  try {
    return JSON.parse(raw) as RagExtraInfo
  } catch {
    return null
  }
}

function getChunkRefs(msg: ChatMessage): number[] {
  const parsed = parseExtraInfo(msg.extraInfo)
  const ids = parsed?.rag?.chunkIds
  if (!Array.isArray(ids)) return []
  return ids.filter((id) => Number.isFinite(id))
}

function getChunkSourceLabel(chunkId: number): string {
  return chunkFileNameMap.value[chunkId] || '未知来源'
}

async function loadChunkFileMap(chunkIds: number[]) {
  if (!chunkIds.length) return
  try {
    const res = await request.post('/api/knowledge/files/chunk-file-map', { chunkIds }) as { code: number; data?: Record<string, string> }
    if (res.code === 200 && res.data && typeof res.data === 'object') {
      const nextMap: Record<number, string> = { ...chunkFileNameMap.value }
      Object.entries(res.data).forEach(([k, v]) => {
        const id = Number(k)
        if (Number.isFinite(id) && typeof v === 'string') {
          nextMap[id] = v
        }
      })
      chunkFileNameMap.value = nextMap
    }
  } catch {
    // ignore
  }
}

async function refreshChunkRefsFromMessages() {
  const ids = Array.from(new Set(
    messages.value
      .filter((m) => m.role === 'assistant')
      .flatMap((m) => getChunkRefs(m))
  ))
  await loadChunkFileMap(ids)
}

function hasParsingFiles(): boolean {
  return knowledgeFiles.value.some((f) => f.status === 0)
}

function stopFileStatusPolling() {
  if (fileStatusTimer.value != null) {
    window.clearInterval(fileStatusTimer.value)
    fileStatusTimer.value = null
  }
}

function startFileStatusPolling() {
  stopFileStatusPolling()
  if (!currentSessionId.value) return
  fileStatusTimer.value = window.setInterval(async () => {
    await loadKnowledgeFiles()
    if (!hasParsingFiles()) stopFileStatusPolling()
  }, 3000)
}

async function loadKnowledgeFiles() {
  if (!currentSessionId.value) {
    knowledgeFiles.value = []
    return
  }
  try {
    const res = await request.get(`/api/knowledge/files?sessionId=${currentSessionId.value}`) as { code: number; data?: KnowledgeFile[] }
    if (res.code === 200 && Array.isArray(res.data)) {
      knowledgeFiles.value = res.data
      if (hasParsingFiles()) startFileStatusPolling()
    }
  } catch {
    // ignore
  }
}

async function retryFile(file: KnowledgeFile) {
  if (file.status !== -1) return
  try {
    const res = await request.post(`/api/knowledge/files/${file.id}/retry`) as { code: number; msg?: string }
    if (res.code === 200) {
      ElMessage.success('已重新投递解析任务')
      await loadKnowledgeFiles()
      startFileStatusPolling()
    } else ElMessage.error(res.msg || '重试失败')
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '重试失败')
  }
}

function triggerUpload() {
  if (!currentSessionId.value) {
    ElMessage.warning('请先选择会话')
    return
  }
  fileInputRef.value?.click()
}

async function onFileChange(event: Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  if (!file || !currentSessionId.value) return

  const lowerName = file.name.toLowerCase()
  if (!lowerName.endsWith('.pdf') && !lowerName.endsWith('.txt')) {
    ElMessage.warning('仅支持上传 PDF/TXT 文件')
    input.value = ''
    return
  }

  try {
    uploading.value = true
    const form = new FormData()
    form.append('file', file)
    form.append('sessionId', String(currentSessionId.value))

    const res = await request.post('/api/knowledge/files/upload', form, {
      headers: { 'Content-Type': 'multipart/form-data' },
    }) as { code: number; msg?: string }

    if (res.code === 200) {
      ElMessage.success('文件已上传，正在解析')
      await loadKnowledgeFiles()
      startFileStatusPolling()
    } else {
      ElMessage.error(res.msg || '上传失败')
    }
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '上传失败')
  } finally {
    uploading.value = false
    input.value = ''
  }
}

async function loadSessions() {
  try {
    const res = await request.get('/api/chat/sessions') as { code: number; data?: ChatSession[] }
    if (res.code === 200 && Array.isArray(res.data)) {
      sessions.value = res.data
      if (sessions.value.length > 0 && !currentSessionId.value) {
        await selectSession(sessions.value[0].id)
      } else if (sessions.value.length === 0) {
        await createNewTopic()
      }
    }
  } catch {
    ElMessage.error('加载会话失败')
  }
}

async function selectSession(id: number) {
  stopFileStatusPolling()
  currentSessionId.value = id
  loading.value = true
  try {
    const res = await request.get(`/api/chat/sessions/${id}/messages`) as { code: number; data?: ChatMessage[] }
    if (res.code === 200 && Array.isArray(res.data)) {
      messages.value = res.data
      await refreshChunkRefsFromMessages()
    }
    await loadKnowledgeFiles()
  } catch {
    ElMessage.error('加载消息失败')
  } finally {
    loading.value = false
  }
}

async function createNewTopic() {
  try {
    const res = await request.post('/api/chat/sessions', { title: '新对话' }) as { code: number; data?: ChatSession }
    if (res.code === 200 && res.data) {
      sessions.value.unshift(res.data)
      await selectSession(res.data.id)
    }
  } catch {
    ElMessage.error('创建会话失败')
  }
}

async function togglePin(s: ChatSession) {
  try {
    const newPinned = s.isPinned === 1 ? 0 : 1
    await request.post(`/api/chat/sessions/${s.id}/pin`, { pinned: newPinned })
    await loadSessions()
  } catch {
    ElMessage.error('操作失败')
  }
}

async function handleRename(s: ChatSession) {
  const newTitle = prompt('请输入新标题', s.title)
  if (!newTitle || newTitle === s.title) return
  try {
    await request.put(`/api/chat/sessions/${s.id}`, { title: newTitle })
    s.title = newTitle
  } catch {
    ElMessage.error('重命名失败')
  }
}

async function handleDelete(s: ChatSession) {
  try {
    await ElMessageBox.confirm(`确定要删除会话「${s.title}」吗？`, '删除确认', {
      confirmButtonText: '删除',
      cancelButtonText: '取消',
      type: 'warning',
    })

    await request.delete(`/api/chat/sessions/${s.id}`)
    sessions.value = sessions.value.filter(item => item.id !== s.id)
    if (currentSessionId.value === s.id) {
      if (sessions.value.length > 0) await selectSession(sessions.value[0].id)
      else await createNewTopic()
    }
  } catch (e) {
    if (e === 'cancel') return
    ElMessage.error('删除失败')
  }
}

async function loadMessages() {
  await loadSessions()
}

async function refreshUser() {
  try {
    const res = await request.get('/api/auth/me') as { code: number; data?: import('@/stores/auth').UserInfo }
    if (res.code === 200 && res.data) auth.setUser(res.data)
  } catch {}
}

function normalizeMarkdown(text: string) {
  let t = text || ''
  t = t.replace(/\r\n/g, '\n')

  t = t.replace(/(^|\n)(#{1,6})([^\s#])/g, '$1$2 $3')
  t = t.replace(/([^\n])\s*(#{2,6})([^\s#])/g, '$1\n$2 $3')
  t = t.replace(/([^\n])(\n#{1,6}\s)/g, '$1\n$2')
  t = t.replace(/(#{1,6}\s[^\n]+)\n([^\n#])/g, '$1\n\n$2')
  t = t.replace(/([^\n])([1-9]\d?\.)/g, '$1\n$2 ')
  t = t.replace(/([。！？；])(?=[\u4e00-\u9fa5A-Za-z0-9])/g, '$1\n\n')

  t = t.replace(/\\boldsymbol\{([^}]+)\}/g, '**$1**')
  t = t.replace(/\$/g, '')

  t = t.replace(/\n{3,}/g, '\n\n')

  return t
}

function renderMarkdown(text: string) {
  return md.render(normalizeMarkdown(text))
}

async function send() {
  if (!auth.isLoggedIn()) {
    ElMessage.warning('请先登录后再开始对话')
    goLogin()
    return
  }

  const text = inputText.value.trim()
  const images = [...pendingImageUrls.value]
  if ((!text && images.length === 0) || sending.value) return
  if (!currentSessionId.value) {
    ElMessage.warning('请先创建或选择会话')
    return
  }

  sending.value = true
  inputText.value = ''
  pendingImageUrls.value = []

  messages.value.push({
    id: 0,
    sessionId: currentSessionId.value,
    role: 'user',
    content: text || null,
    reasoningContent: null,
    multimodalData: images.length ? JSON.stringify(images.map((url) => ({ type: 'image', url }))) : null,
    tokenUsage: 0,
    createTime: '',
    localKey: `local-user-${Date.now()}-${Math.random().toString(36).slice(2, 8)}`,
  })
  const assistantIndex = messages.value.length
  messages.value.push({
    id: 0,
    sessionId: currentSessionId.value,
    role: 'assistant',
    content: '',
    reasoningContent: '',
    tokenUsage: 0,
    createTime: '',
    localKey: `local-assistant-${Date.now()}-${Math.random().toString(36).slice(2, 8)}`,
  })
  await nextTick()
  scrollToBottom(true)

  try {
    if (agentMode.value) {
      const res = await request.post('/api/agent/chat', { message: text }) as {
        code: number
        msg?: string
        data?: { intent?: string; toolResult?: string | null; answer?: string | null }
      }
      if (res.code !== 200 || !res.data) throw new Error(res.msg || 'Agent 请求失败')

      const contentParts: string[] = []
      if (res.data.intent) contentParts.push(`**意图识别**：${res.data.intent}`)
      if (res.data.toolResult) contentParts.push(`**工具结果**：\n${res.data.toolResult}`)
      contentParts.push(`**最终回答**：\n${res.data.answer || ''}`)
      messages.value[assistantIndex].content = contentParts.join('\n\n')
      await refreshUser()
      return
    }

    const res = await fetch(`/api/chat/stream`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Authorization: `Bearer ${auth.token}`,
      },
      body: JSON.stringify({
        message: text,
        imageUrls: images,
        sessionId: currentSessionId.value,
        deepThinking: deepThinking.value
      }),
    })

    if (!res.ok) {
      const err = await res.json().catch(() => ({}))
      throw new Error((err as { msg?: string }).msg || `请求失败: ${res.status}`)
    }

    const reader = res.body?.getReader()
    if (!reader) throw new Error('无法读取响应流')

    const decoder = new TextDecoder('utf-8')
    let inThink = false
    let sseBuffer = ''
    let eventName = 'content'
    let dataLines: string[] = []

    const applyContentChunk = async (chunk: string) => {
      let rest = chunk
      while (rest.length > 0) {
        if (!inThink) {
          const idx = rest.indexOf('<think>')
          if (idx === -1) {
            messages.value[assistantIndex].content = (messages.value[assistantIndex].content || '') + rest
            rest = ''
          } else {
            const before = rest.slice(0, idx)
            if (before) messages.value[assistantIndex].content = (messages.value[assistantIndex].content || '') + before
            rest = rest.slice(idx + '<think>'.length)
            inThink = true
          }
        } else {
          const idx = rest.indexOf('</think>')
          if (idx === -1) {
            messages.value[assistantIndex].reasoningContent = (messages.value[assistantIndex].reasoningContent || '') + rest
            rest = ''
          } else {
            const before = rest.slice(0, idx)
            if (before) messages.value[assistantIndex].reasoningContent = (messages.value[assistantIndex].reasoningContent || '') + before
            rest = rest.slice(idx + '</think>'.length)
            inThink = false
          }
        }
      }
      await nextTick()
      scrollToBottom()
    }

    const flushSseEvent = async () => {
      const payload = dataLines.join('\n')
      if (!payload) {
        eventName = 'content'
        dataLines = []
        return
      }

      if (eventName === 'reasoning') {
        messages.value[assistantIndex].reasoningContent = (messages.value[assistantIndex].reasoningContent || '') + payload
        await nextTick()
        scrollToBottom()
      } else if (eventName === 'content') {
        await applyContentChunk(payload)
      }

      eventName = 'content'
      dataLines = []
    }

    while (true) {
      const { done, value } = await reader.read()
      if (done) {
        if (sseBuffer.length > 0) {
          const tailLines = sseBuffer.split('\n')
          for (const rawLine of tailLines) {
            const line = rawLine.endsWith('\r') ? rawLine.slice(0, -1) : rawLine
            if (line.startsWith('event:')) {
              eventName = line.slice(6).trim() || 'content'
            } else if (line.startsWith('data:')) {
              const data = line.startsWith('data: ') ? line.slice(6) : line.slice(5)
              if (data.trim() !== '[DONE]') dataLines.push(data)
            }
          }
          await flushSseEvent()
        }
        break
      }

      sseBuffer += decoder.decode(value, { stream: true })

      let newlineIndex = sseBuffer.indexOf('\n')
      while (newlineIndex !== -1) {
        const rawLine = sseBuffer.slice(0, newlineIndex)
        sseBuffer = sseBuffer.slice(newlineIndex + 1)
        const line = rawLine.endsWith('\r') ? rawLine.slice(0, -1) : rawLine

        if (line === '') {
          await flushSseEvent()
        } else if (line.startsWith('event:')) {
          eventName = line.slice(6).trim() || 'content'
        } else if (line.startsWith('data:')) {
          const data = line.startsWith('data: ') ? line.slice(6) : line.slice(5)
          if (data.trim() === '[DONE]') {
            await flushSseEvent()
            break
          }
          dataLines.push(data)
        }

        newlineIndex = sseBuffer.indexOf('\n')
      }
    }

    await refreshUser()
    await loadSessions()
    await loadKnowledgeFiles()
    await refreshChunkRefsFromMessages()
  } catch (e) {
    const msg = e instanceof Error ? e.message : '请求异常'
    messages.value[assistantIndex].content = `[错误] ${msg}`
    ElMessage.error(msg)
  } finally {
    sending.value = false
  }
}

watch(
  () => currentSessionId.value,
  async () => {
    autoScrollEnabled.value = true
    await nextTick()
    scrollToBottom(true)
  }
)

watch(
  () => isRegisterMode.value,
  (val) => {
    if (!val) {
      registerEmailCode.value = ''
      if (!isResetMode.value) {
        clearEmailCodeTimer()
        emailCodeCountdown.value = 0
      }
    }
  }
)

watch(
  () => isResetMode.value,
  (val) => {
    if (!val) {
      resetEmailCode.value = ''
      if (!isRegisterMode.value) {
        clearEmailCodeTimer()
        emailCodeCountdown.value = 0
      }
    }
  }
)

onMounted(async () => {
  if (auth.isLoggedIn()) {
    await loadMessages()
    await refreshUser()
    await nextTick()
    scrollToBottom(true)
  } else {
    loading.value = false
  }
})

onUnmounted(() => {
  stopFileStatusPolling()
  clearEmailCodeTimer()
})
</script>

<template>
  <div class="doubao-page">
    <aside class="left-panel">
      <div class="brand">Mini-Doubao</div>

      <template v-if="auth.isLoggedIn()">
        <button class="new-btn" @click="createNewTopic">+ 新对话</button>

        <div class="tool-row">
          <button class="ghost-btn" @click="loadKnowledgeFiles">刷新知识库</button>
        </div>

        <div class="session-title">历史对话</div>
        <div class="session-scroll">
          <div
            v-for="s in sessions"
            :key="s.id"
            :class="['s-item', currentSessionId === s.id ? 'active' : '']"
            @click="selectSession(s.id)"
          >
            <div class="s-main">{{ s.title }}</div>
            <div class="s-ops" @click.stop>
              <span @click="togglePin(s)">{{ s.isPinned === 1 ? '取消置顶' : '置顶' }}</span>
              <span @click="handleRename(s)">改名</span>
              <span class="danger" @click="handleDelete(s)">删除</span>
            </div>
          </div>
        </div>

        <div v-if="knowledgeFiles.length" class="files-box">
          <div class="files-head">
            <span>文件 {{ fileSummary.total }}</span>
            <el-switch v-model="onlyFailedFiles" inline-prompt active-text="仅失败" inactive-text="全部" />
          </div>
          <div v-for="f in sortedKnowledgeFiles" :key="f.id" class="f-item">
            <div class="f-name" :title="f.fileName">{{ f.fileName }}</div>
            <div class="f-status" :class="`status-${f.status}`">{{ fileStatusText(f.status) }}</div>
            <button v-if="f.status === -1" class="retry" @click="retryFile(f)">重试</button>
          </div>
        </div>

        <input ref="fileInputRef" type="file" class="hidden-file-input" accept=".pdf,.txt" @change="onFileChange" />
      </template>

      <div v-else class="left-login-tip">登录后可查看历史对话与知识文件</div>
    </aside>

    <main class="main-panel">
      <div class="top-right">
        <template v-if="auth.isLoggedIn()">
          <span>Token {{ auth.user?.tokenBalance ?? 0 }}</span>
          <span class="user-name">{{ auth.user?.username || auth.user?.email || auth.user?.phone || '用户' }}</span>
          <button v-if="isAdmin" class="admin-btn" @click="goAdmin">管理后台</button>
          <button class="top-btn" @click="logout">退出</button>
        </template>
        <template v-else>
          <button class="top-btn" @click="goLogin">登录</button>
        </template>
      </div>

      <div v-if="messages.length <= 1" class="welcome-wrap">
        <h1>你好，我是 Mini-Doubao</h1>
        <div class="suggest-grid">
          <button v-for="q in suggestedQuestions" :key="q" class="suggest-item" @click="useSuggestion(q)">{{ q }}</button>
        </div>
      </div>

      <div ref="msgListRef" class="msg-list" v-loading="loading" @scroll="handleMsgListScroll">
        <div v-if="!loading && messages.length === 0" class="empty-chat">开始你的第一条对话吧</div>
        <div v-for="(msg, index) in messages" :key="msg.id > 0 ? `msg-${msg.id}` : (msg.localKey || `tmp-${index}`)" :class="['msg', msg.role]">
          <div class="role">{{ msg.role === 'user' ? '我' : 'Mini-Doubao' }}</div>

          <div v-if="msg.role === 'assistant' && msg.reasoningContent" class="reasoning">
            <div class="reasoning-head">
              <span>思考过程</span>
              <button class="reasoning-toggle" @click="toggleReasoning(msg, index)">
                {{ isReasoningExpanded(msg, index) ? '收起' : '展开' }}
              </button>
            </div>
            <div v-if="isReasoningExpanded(msg, index)" class="reasoning-body" v-html="renderMarkdown(displayedReasoning(msg))"></div>
          </div>

          <div class="content" v-html="renderMarkdown(displayedContent(msg, index))"></div>

          <div v-if="parseMessageImages(msg).length" class="msg-images">
            <img
              v-for="(img, i) in parseMessageImages(msg)"
              :key="i"
              :src="img"
              class="chat-image"
              alt="用户上传图片"
              @click="previewImages(parseMessageImages(msg), i)"
            />
          </div>

          <div v-if="msg.role === 'assistant' && getChunkRefs(msg).length" class="refs">
            <span v-for="cid in getChunkRefs(msg)" :key="cid" class="ref-chip" :title="getChunkSourceLabel(cid)">#{{ cid }}·{{ getChunkSourceLabel(cid) }}</span>
          </div>
        </div>
      </div>

      <div class="input-wrap">
        <el-input
          v-model="inputText"
          type="textarea"
          :rows="2"
          :placeholder="auth.isLoggedIn() ? '发送消息给 Mini-Doubao...' : '请先登录后再开始对话'"
          :disabled="sending || !auth.isLoggedIn()"
          @keydown.enter.exact.prevent="send()"
        />

        <input ref="chatImageInputRef" type="file" accept="image/*" class="hidden-file-input" @change="onChatImageChange" />

        <div v-if="pendingImageUrls.length" class="pending-images">
          <div v-for="(url, idx) in pendingImageUrls" :key="idx" class="pending-item">
            <img :src="url" alt="待发送图片" />
            <button class="remove-pending" @click="removePendingImage(idx)">×</button>
          </div>
        </div>

        <div class="input-actions">
          <div class="left-actions">
            <button
              class="think-btn"
              :class="{ active: deepThinking }"
              :disabled="!auth.isLoggedIn()"
              @click="deepThinking = !deepThinking"
            >
              深度思考: {{ deepThinking ? '开' : '关' }}
            </button>

            <button class="img-btn" :disabled="!auth.isLoggedIn() || chatImageUploading" @click="triggerChatImageUpload">
              {{ chatImageUploading ? '上传中...' : '上传图片' }}
            </button>

            <button
              class="kb-btn"
              :disabled="!auth.isLoggedIn() || uploading"
              @click="triggerUpload"
            >
              {{ uploading ? '上传中...' : '上传知识' }}
            </button>
            <span class="hint">Enter 发送，Shift + Enter 换行</span>
          </div>
          <el-button type="primary" round :loading="sending" @click="send">发送</el-button>
        </div>
      </div>
    </main>

    <el-image-viewer
      v-if="imagePreviewVisible"
      :url-list="imagePreviewUrls"
      :initial-index="imagePreviewIndex"
      :infinite="true"
      @close="imagePreviewVisible = false"
    />

    <el-dialog
      v-model="loginDialogVisible"
      width="460px"
      align-center
      :show-close="true"
      append-to-body
      class="login-dialog"
    >
      <div class="login-card">
        <div class="login-banner">
          <div class="login-title">{{ isRegisterMode ? '创建你的账号' : '欢迎回来' }}</div>
          <div class="login-subtitle">{{ isRegisterMode ? '邮箱验证码注册，更安全' : '登录后继续你的 AI 对话' }}</div>
        </div>

        <div class="login-form">
          <el-radio-group
            v-model="isRegisterMode"
            class="mode-switch"
            size="large"
            @change="isResetMode = false"
          >
            <el-radio-button :value="false">登录</el-radio-button>
            <el-radio-button :value="true">注册</el-radio-button>
          </el-radio-group>

          <el-input v-model="loginEmail" placeholder="请输入邮箱" class="input-field" />

          <div v-if="isRegisterMode || isResetMode" class="sms-row">
            <el-input
              v-if="isResetMode"
              v-model="resetEmailCode"
              placeholder="请输入邮箱验证码"
              maxlength="6"
              class="input-field sms-input"
            />
            <el-input
              v-else
              v-model="registerEmailCode"
              placeholder="请输入邮箱验证码"
              maxlength="6"
              class="input-field sms-input"
            />
            <el-button
              class="sms-btn"
              :disabled="emailCodeSending || emailCodeCountdown > 0"
              @click="sendRegisterCode"
            >
              {{ emailCodeCountdown > 0 ? `${emailCodeCountdown}s 后重试` : '发送验证码' }}
            </el-button>
          </div>

          <el-input
            v-if="isRegisterMode"
            v-model="loginUsername"
            placeholder="设置用户名"
            class="input-field"
          />

          <el-input
            v-model="loginPassword"
            type="password"
            :placeholder="isResetMode ? '请输入新密码（至少 6 位）' : '请输入密码（至少 6 位）'"
            show-password
            class="input-field"
            @keyup.enter="submitLogin"
          />

          <div class="login-links" v-if="!isRegisterMode">
            <button class="link-btn" @click="isResetMode = !isResetMode">
              {{ isResetMode ? '返回登录' : '忘记密码？' }}
            </button>
          </div>

          <el-button type="primary" :loading="loginLoading" class="submit-btn" @click="submitLogin">
            {{ isResetMode ? '重置密码' : (isRegisterMode ? '注册并登录' : '立即登录') }}
          </el-button>
        </div>
      </div>
    </el-dialog>
  </div>
</template>

<style scoped>
.doubao-page {
  height: calc(100vh - 40px);
  display: flex;
  background: #f5f5f6;
  border-radius: 14px;
  overflow: hidden;
}

.left-panel {
  width: 280px;
  background: #eceef1;
  border-right: 1px solid #dde1e7;
  padding: 14px 12px;
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.brand {
  font-size: 24px;
  font-weight: 700;
  padding: 6px 10px;
}

.new-btn {
  width: 100%;
  border: 1px solid #c7d8ff;
  background: #e7f0ff;
  color: #2468f2;
  border-radius: 12px;
  padding: 10px 12px;
  font-weight: 600;
  cursor: pointer;
}

.tool-row {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 8px;
}

.ghost-btn {
  border: 1px solid #d3d8e0;
  background: #fff;
  border-radius: 10px;
  padding: 8px;
  cursor: pointer;
}

.session-title {
  font-size: 13px;
  color: #7f8794;
  margin-top: 6px;
}

.session-scroll {
  flex: 1;
  overflow: auto;
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.s-item {
  background: transparent;
  border-radius: 10px;
  padding: 8px;
  cursor: pointer;
}

.s-item.active,
.s-item:hover {
  background: #dfe4eb;
}

.s-main {
  font-size: 13px;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.s-ops {
  margin-top: 6px;
  display: flex;
  gap: 8px;
  font-size: 12px;
  color: #6f7785;
  opacity: 0;
  transition: opacity 0.2s ease;
}

.s-item:hover .s-ops,
.s-item.active .s-ops {
  opacity: 1;
}

.s-ops span {
  cursor: pointer;
  padding: 2px 6px;
  border-radius: 8px;
}

.s-ops span:hover {
  background: #eef2f8;
}

.s-ops .danger { color: #e05a5a; }
.s-ops .danger:hover { background: #ffeaea; }

.files-box {
  border-top: 1px solid #d8dde5;
  padding-top: 8px;
  max-height: 180px;
  overflow: auto;
}

.files-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  font-size: 12px;
  color: #707888;
  margin-bottom: 6px;
}

.f-item {
  display: grid;
  grid-template-columns: 1fr auto auto;
  gap: 6px;
  align-items: center;
  font-size: 12px;
  margin-bottom: 4px;
}

.f-name {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.status-1 { color: #30a46c; }
.status-0 { color: #b08800; }
.status--1 { color: #d24747; }

.retry {
  border: none;
  background: #fff;
  border-radius: 8px;
  padding: 2px 6px;
  cursor: pointer;
}

.main-panel {
  flex: 1;
  display: flex;
  flex-direction: column;
  position: relative;
  padding: 18px 24px;
}

.top-right {
  display: flex;
  justify-content: flex-end;
  align-items: center;
  gap: 10px;
  color: #7a828f;
  font-size: 13px;
}

.user-name {
  color: #2f3747;
  font-weight: 600;
}

.top-btn {
  border: none;
  background: #151a23;
  color: #fff;
  border-radius: 999px;
  padding: 7px 14px;
  cursor: pointer;
  font-size: 12px;
}

.admin-btn {
  border: 1px solid #8fb5ff;
  background: #e9f1ff;
  color: #2f6fed;
  border-radius: 999px;
  padding: 7px 14px;
  cursor: pointer;
  font-size: 12px;
}

.left-login-tip {
  margin-top: 8px;
  font-size: 13px;
  color: #7f8794;
}

.welcome-wrap {
  margin: auto;
  text-align: center;
}

.welcome-wrap h1 {
  font-size: 46px;
  margin-bottom: 16px;
}

.suggest-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(160px, 1fr));
  gap: 10px;
  max-width: 820px;
}

.suggest-item {
  border: none;
  background: #ececef;
  color: #2f3747;
  border-radius: 999px;
  padding: 10px 14px;
  cursor: pointer;
  font-size: 13px;
}

.msg-list {
  flex: 1;
  overflow: auto;
  padding: 8px 20px 160px;
}

.msg {
  margin: 16px auto;
  max-width: 860px;
  padding: 12px 14px;
  border-radius: 14px;
  background: #f8fafc;
  border: 1px solid #e8edf5;
}

.msg.user {
  background: #eef4ff;
  border-color: #d9e5ff;
}

.msg.assistant {
  background: #ffffff;
}

.role {
  font-weight: 600;
}

.empty-chat {
  text-align: center;
  color: #8a91a0;
  margin-top: 24px;
}

.reasoning {
  margin-top: 8px;
  background: #f2f2f3;
  color: #666;
  border-radius: 10px;
  padding: 10px 12px;
}

.reasoning-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 12px;
  color: #6d7480;
  margin-bottom: 6px;
}

.reasoning-toggle {
  border: none;
  background: transparent;
  color: #2f6fed;
  cursor: pointer;
  font-size: 12px;
}

.reasoning-body {
  white-space: pre-wrap;
  line-height: 1.7;
}

.content {
  margin-top: 8px;
  line-height: 1.8;
}

.msg-images {
  margin-top: 8px;
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
}

.chat-image {
  width: 220px;
  max-width: 100%;
  border-radius: 10px;
  border: 1px solid #e5e7eb;
  object-fit: cover;
  cursor: zoom-in;
  transition: transform 0.2s ease, box-shadow 0.2s ease;
}

.chat-image:hover {
  transform: translateY(-1px);
  box-shadow: 0 8px 20px rgba(15, 23, 42, 0.12);
}

.refs {
  margin-top: 8px;
  display: flex;
  gap: 6px;
  flex-wrap: wrap;
}

.ref-chip {
  font-size: 12px;
  background: #edf7ed;
  color: #2e8a5f;
  border-radius: 999px;
  padding: 3px 8px;
}

.input-wrap {
  position: absolute;
  left: 50%;
  bottom: 20px;
  transform: translateX(-50%);
  width: min(900px, calc(100% - 80px));
  background: #fff;
  border: 1px solid #dde2ea;
  box-shadow: 0 12px 30px rgba(20, 20, 20, 0.08);
  border-radius: 20px;
  padding: 12px;
}

.pending-images {
  margin-top: 8px;
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
}

.pending-item {
  position: relative;
}

.pending-item img {
  width: 72px;
  height: 72px;
  object-fit: cover;
  border-radius: 8px;
  border: 1px solid #e5e7eb;
}

.remove-pending {
  position: absolute;
  top: -6px;
  right: -6px;
  width: 18px;
  height: 18px;
  border-radius: 999px;
  border: none;
  background: #111827;
  color: #fff;
  cursor: pointer;
  line-height: 18px;
  font-size: 12px;
}

.input-actions {
  margin-top: 8px;
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 10px;
}

.left-actions {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.think-btn,
.kb-btn,
.img-btn {
  border: 1px solid #cfd6e4;
  background: #f4f6fb;
  color: #3a4354;
  border-radius: 12px;
  padding: 6px 12px;
  font-size: 13px;
  cursor: pointer;
}

.think-btn.active {
  border-color: #8fb5ff;
  background: #e9f1ff;
  color: #2f6fed;
}

.kb-btn {
  background: #fff;
}

.img-btn {
  background: #fff7ed;
  border-color: #fed7aa;
  color: #c2410c;
}

.think-btn:disabled,
.kb-btn:disabled,
.img-btn:disabled {
  opacity: 0.55;
  cursor: not-allowed;
}

.hint {
  color: #8a91a0;
  font-size: 12px;
}

.hidden-file-input {
  display: none;
}

:deep(.login-dialog .el-dialog) {
  border-radius: 20px;
  overflow: hidden;
  padding: 0;
}

:deep(.login-dialog .el-dialog__header) {
  padding: 0;
  margin: 0;
}

:deep(.login-dialog .el-dialog__body) {
  padding: 0;
}

.login-card {
  background: #fff;
}

.login-banner {
  background: linear-gradient(135deg, #2f6fed, #5b8cff);
  color: #fff;
  padding: 22px 24px;
}

.login-title {
  font-size: 22px;
  font-weight: 700;
}

.login-subtitle {
  margin-top: 6px;
  font-size: 13px;
  opacity: 0.92;
}

.login-form {
  padding: 20px 24px 24px;
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.mode-switch {
  align-self: center;
  margin-bottom: 4px;
}

.input-field {
  width: 100%;
}

.sms-row {
  display: grid;
  grid-template-columns: 1fr auto;
  gap: 10px;
}

.sms-btn {
  min-width: 120px;
  border-radius: 10px;
}

.submit-btn {
  margin-top: 6px;
  width: 100%;
  height: 42px;
  border-radius: 12px;
  font-weight: 600;
}

.content :deep(pre),
.reasoning-body :deep(pre) {
  background: #0b1020;
  color: #e6edf3;
  padding: 12px;
  border-radius: 8px;
  overflow: auto;
}

@media (max-width: 1100px) {
  .left-panel {
    width: 236px;
  }

  .main-panel {
    padding: 14px 12px;
  }

  .input-wrap {
    width: calc(100% - 28px);
    bottom: 12px;
  }

  .suggest-grid {
    grid-template-columns: repeat(2, minmax(140px, 1fr));
  }
}

@media (max-width: 768px) {
  .doubao-page {
    flex-direction: column;
    height: auto;
    min-height: calc(100vh - 40px);
  }

  .left-panel {
    width: 100%;
    border-right: none;
    border-bottom: 1px solid #dde1e7;
    max-height: 260px;
  }

  .msg-list {
    padding: 8px 8px 180px;
  }

  .input-actions {
    flex-direction: column;
    align-items: stretch;
  }

  .left-actions {
    width: 100%;
  }

  .hint {
    width: 100%;
  }

  .welcome-wrap h1 {
    font-size: 32px;
  }

  .suggest-grid {
    grid-template-columns: 1fr;
  }
}
</style>
