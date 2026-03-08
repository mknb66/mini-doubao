# Mini-Doubao

AI 全栈项目骨架，包含 Spring Boot 后端与 Vue 3 前端。

## 项目结构

- `backend/` — Spring Boot 3.2 后端（Java 17, Maven）
- `frontend/` — Vue 3 + Vite + TypeScript 前端

## 后端运行

```bash
cd backend
mvn spring-boot:run
```

默认端口：`8080`。环境变量 `DOUBAO_API_KEY` 可选，用于 Spring AI 豆包接口。

**说明**：若使用仅指向阿里云等镜像的 Maven 配置，需在 `settings.xml` 中允许访问 Spring 仓库（如 `https://repo.spring.io/milestone` 与 Maven Central），否则 Spring AI 等依赖可能无法解析。本机无自定义镜像时可直接使用上述命令。

## 前端运行

```bash
cd frontend
npm install
npm run dev
```

默认端口：`5173`。开发环境下 `/api` 会代理到 `http://localhost:8080`。

## 联调验证

1. 先启动后端，再启动前端。
2. 打开前端首页，点击「检查后端状态」，应显示 `Backend is running!`。
