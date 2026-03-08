<script setup lang="ts">
import { ref, nextTick } from 'vue'

// 消息项：user 为用户，ai 为豆包回复
interface Message {
  role: 'user' | 'ai'
  content: string
}

const messages = ref<Message[]>([])
const inputText = ref('')
const sending = ref(false)

// 发送消息并请求流式回复，打字机效果：将流式片段追加到最后一条 AI 消息的 content
async function send() {
  const text = inputText.value.trim()
  if (!text || sending.value) return

  sending.value = true
  inputText.value = ''

  // 1. 追加用户消息
  messages.value.push({ role: 'user', content: text })
  // 2. 追加一条空的 AI 消息，后续把流式内容追加到这里
  messages.value.push({ role: 'ai', content: '' })
  const aiIndex = messages.value.length - 1

  try {
    const base = import.meta.env.DEV ? '' : ''
    const url = `${base}/api/test/stream?message=${encodeURIComponent(text)}`
    const response = await fetch(url)

    if (!response.ok) {
      throw new Error(`请求失败: ${response.status}`)
    }

    const reader = response.body?.getReader()
    if (!reader) {
      throw new Error('无法读取响应流')
    }

    const decoder = new TextDecoder('utf-8')
    let buffer = ''

    // 从一行或整段里取出所有 "data: xxx" 的正文并拼接（支持一个事件里多行 data）
    function extractDataPayload(eventBlock: string): string {
      return eventBlock
        .split('\n')
        .filter((line) => line.startsWith('data:'))
        .map((line) => (line.startsWith('data: ') ? line.slice(6) : line.slice(5)).trim())
        .join('\n')
    }

    // 3. 循环读取流，解析 SSE（data: xxx\n\n）并追加到当前 AI 消息
    while (true) {
      const { done, value } = await reader.read()
      if (done) break

      buffer += decoder.decode(value, { stream: true })
      const parts = buffer.split('\n\n')
      buffer = parts.pop() ?? ''

      for (const part of parts) {
        const content = extractDataPayload(part)
        if (content) {
          messages.value[aiIndex].content += content
          await nextTick()
        }
      }
    }

    // 处理最后可能剩余的一段
    const last = extractDataPayload(buffer)
    if (last) messages.value[aiIndex].content += last
  } catch (e) {
    const msg = e instanceof Error ? e.message : '请求异常'
    messages.value[aiIndex].content = `[错误] ${msg}`
  } finally {
    sending.value = false
  }
}
</script>

<template>
  <div class="test-chat">
    <h1 class="title">豆包连通性测试</h1>

    <div class="message-list">
      <div
        v-for="(msg, index) in messages"
        :key="index"
        :class="['message-item', msg.role]"
      >
        <span class="role">{{ msg.role === 'user' ? '用户' : '豆包' }}</span>
        <div class="content">{{ msg.content || '（思考中…）' }}</div>
      </div>
    </div>

    <div class="input-area">
      <el-input
        v-model="inputText"
        placeholder="输入消息后发送，测试豆包流式回复"
        clearable
        :disabled="sending"
        @keyup.enter="send"
      />
      <el-button type="primary" :loading="sending" @click="send">
        发送
      </el-button>
    </div>
  </div>
</template>

<style scoped>
.test-chat {
  display: flex;
  flex-direction: column;
  height: 100%;
  max-width: 720px;
  margin: 0 auto;
}
.title {
  font-size: 20px;
  margin-bottom: 16px;
}
.message-list {
  flex: 1;
  overflow: auto;
  border: 1px solid #ebeef5;
  border-radius: 8px;
  padding: 12px;
  background: #fafafa;
  min-height: 200px;
}
.message-item {
  margin-bottom: 12px;
}
.message-item.user .role {
  color: #409eff;
}
.message-item.ai .role {
  color: #67c23a;
}
.content {
  margin-top: 4px;
  white-space: pre-wrap;
  word-break: break-word;
}
.input-area {
  display: flex;
  gap: 12px;
  margin-top: 16px;
  align-items: center;
}
.input-area .el-input {
  flex: 1;
}
</style>
