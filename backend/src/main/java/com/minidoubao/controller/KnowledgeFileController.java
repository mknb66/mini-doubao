package com.minidoubao.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.minidoubao.common.Result;
import com.minidoubao.entity.KnowledgeChunk;
import com.minidoubao.entity.KnowledgeFile;
import com.minidoubao.mapper.KnowledgeChunkMapper;
import com.minidoubao.mapper.KnowledgeFileMapper;
import com.minidoubao.mq.RagIngestMessage;
import com.minidoubao.mq.RagIngestProducer;
import com.minidoubao.service.ChatService;
import com.minidoubao.service.MinioService;
import com.minidoubao.util.JwtUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 知识库文件管理：上传、列表、状态查询
 */
@Slf4j
@RestController
@RequestMapping("/api/knowledge/files")
@RequiredArgsConstructor
public class KnowledgeFileController {

    private final MinioService minioService;
    private final KnowledgeFileMapper knowledgeFileMapper;
    private final KnowledgeChunkMapper knowledgeChunkMapper;
    private final RagIngestProducer ragIngestProducer;
    private final JwtUtil jwtUtil;
    private final ChatService chatService;

    private Long getUserId(String auth) {
        if (!StringUtils.hasText(auth) || !auth.startsWith("Bearer ")) {
            throw new RuntimeException("未登录");
        }
        return jwtUtil.getUserId(auth.substring(7).trim());
    }

    /**
     * 上传文件并关联会话
     */
    @PostMapping("/upload")
    public Result<KnowledgeFile> upload(
            @RequestHeader("Authorization") String auth,
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "sessionId", required = false) Long sessionId
    ) {
        Long userId = getUserId(auth);

        if (sessionId != null) {
            chatService.requireSessionOwned(userId, sessionId);
        }

        // 1. 上传到 MinIO
        String fileUrl = minioService.upload(userId, sessionId, file);

        // 2. 写入数据库记录
        KnowledgeFile kFile = new KnowledgeFile();
        kFile.setUserId(userId);
        kFile.setSessionId(sessionId);
        kFile.setFileName(file.getOriginalFilename());
        kFile.setFileUrl(fileUrl);
        kFile.setStatus(0); // 解析中
        knowledgeFileMapper.insert(kFile);

        log.info("[RAG上传] 用户 {} 上传文件 {} 成功，关联会话 {}", userId, kFile.getFileName(), sessionId);

        // 3. 发送 RocketMQ 消息触发异步解析
        try {
            ragIngestProducer.send(new RagIngestMessage(kFile.getId(), userId, fileUrl));
            log.info("[RAG上传] 已向 RocketMQ 投递解析任务，fileId: {}", kFile.getId());
        } catch (Exception e) {
            log.error("[RAG上传] RocketMQ 任务投递失败", e);
            String errMsg = e.getMessage();
            if (errMsg != null && errMsg.length() > 200) {
                errMsg = errMsg.substring(0, 200);
            }
            knowledgeFileMapper.update(null, new LambdaUpdateWrapper<KnowledgeFile>()
                    .set(KnowledgeFile::getStatus, -1)
                    .set(KnowledgeFile::getErrorMsg, errMsg != null ? errMsg : "MQ 投递失败")
                    .eq(KnowledgeFile::getId, kFile.getId()));
            kFile.setStatus(-1);
            kFile.setErrorMsg(errMsg != null ? errMsg : "MQ 投递失败");
            return Result.fail(500, "文件上传成功，但解析任务投递失败，请检查 RocketMQ 后重试");
        }

        return Result.ok(kFile);
    }

    /**
     * 获取文件列表
     */
    @GetMapping
    public Result<List<KnowledgeFile>> list(
            @RequestHeader("Authorization") String auth,
            @RequestParam(value = "sessionId", required = false) Long sessionId
    ) {
        Long userId = getUserId(auth);
        List<KnowledgeFile> list = knowledgeFileMapper.selectList(new LambdaQueryWrapper<KnowledgeFile>()
                .eq(KnowledgeFile::getUserId, userId)
                .eq(sessionId != null, KnowledgeFile::getSessionId, sessionId)
                .orderByDesc(KnowledgeFile::getCreateTime));
        return Result.ok(list);
    }

    /**
     * 获取单个文件详情（含切片数）
     */
    @GetMapping("/{id}")
    public Result<Map<String, Object>> detail(
            @RequestHeader("Authorization") String auth,
            @PathVariable Long id
    ) {
        Long userId = getUserId(auth);
        KnowledgeFile kFile = knowledgeFileMapper.selectById(id);
        if (kFile == null || !userId.equals(kFile.getUserId())) {
            return Result.fail(404, "文件不存在或无权限");
        }

        Long chunkCount = knowledgeChunkMapper.selectCount(new LambdaQueryWrapper<KnowledgeChunk>()
                .eq(KnowledgeChunk::getFileId, id));

        Map<String, Object> map = new HashMap<>();
        map.put("file", kFile);
        map.put("chunkCount", chunkCount);
        return Result.ok(map);
    }

    /**
     * 分页获取文件切片
     */
    @GetMapping("/{id}/chunks")
    public Result<Page<KnowledgeChunk>> chunks(
            @RequestHeader("Authorization") String auth,
            @PathVariable Long id,
            @RequestParam(defaultValue = "1") long current,
            @RequestParam(defaultValue = "10") long size
    ) {
        Long userId = getUserId(auth);
        KnowledgeFile kFile = knowledgeFileMapper.selectById(id);
        if (kFile == null || !userId.equals(kFile.getUserId())) {
            return Result.fail(404, "文件不存在或无权限");
        }

        Page<KnowledgeChunk> page = knowledgeChunkMapper.selectPage(new Page<>(current, size),
                new LambdaQueryWrapper<KnowledgeChunk>()
                        .eq(KnowledgeChunk::getFileId, id)
                        .orderByAsc(KnowledgeChunk::getChunkIndex));

        return Result.ok(page);
    }

    /**
     * 失败文件重试：重新投递 RAG 解析任务
     */
    @PostMapping("/{id}/retry")
    public Result<Void> retry(
            @RequestHeader("Authorization") String auth,
            @PathVariable Long id
    ) {
        Long userId = getUserId(auth);
        KnowledgeFile kFile = knowledgeFileMapper.selectById(id);
        if (kFile == null || !userId.equals(kFile.getUserId())) {
            return Result.fail(404, "文件不存在或无权限");
        }

        if (kFile.getStatus() == null || kFile.getStatus() != -1) {
            return Result.fail(400, "仅失败状态的文件可重试");
        }

        knowledgeFileMapper.update(null, new LambdaUpdateWrapper<KnowledgeFile>()
                .set(KnowledgeFile::getStatus, 0)
                .set(KnowledgeFile::getErrorMsg, null)
                .eq(KnowledgeFile::getId, id)
                .eq(KnowledgeFile::getUserId, userId));

        try {
            ragIngestProducer.send(new RagIngestMessage(kFile.getId(), userId, kFile.getFileUrl()));
            return Result.ok();
        } catch (Exception e) {
            String errMsg = e.getMessage();
            if (errMsg != null && errMsg.length() > 200) {
                errMsg = errMsg.substring(0, 200);
            }
            knowledgeFileMapper.update(null, new LambdaUpdateWrapper<KnowledgeFile>()
                    .set(KnowledgeFile::getStatus, -1)
                    .set(KnowledgeFile::getErrorMsg, errMsg != null ? errMsg : "MQ 投递失败")
                    .eq(KnowledgeFile::getId, id)
                    .eq(KnowledgeFile::getUserId, userId));
            return Result.fail(500, "重试投递失败，请稍后再试");
        }
    }

    /**
     * 根据 chunkIds 获取来源文件名映射（仅返回当前用户有权限的数据）
     */
    @PostMapping("/chunk-file-map")
    public Result<Map<Long, String>> chunkFileMap(
            @RequestHeader("Authorization") String auth,
            @RequestBody Map<String, Object> body
    ) {
        Long userId = getUserId(auth);
        if (body == null || !(body.get("chunkIds") instanceof List<?> rawList) || rawList.isEmpty()) {
            return Result.ok(new HashMap<>());
        }

        List<Long> chunkIds = rawList.stream()
                .map(String::valueOf)
                .map(v -> {
                    try {
                        return Long.valueOf(v);
                    } catch (Exception e) {
                        return null;
                    }
                })
                .filter(java.util.Objects::nonNull)
                .distinct()
                .limit(200)
                .collect(Collectors.toList());

        if (chunkIds.isEmpty()) {
            return Result.ok(new HashMap<>());
        }

        List<KnowledgeChunk> chunks = knowledgeChunkMapper.selectList(new LambdaQueryWrapper<KnowledgeChunk>()
                .in(KnowledgeChunk::getId, chunkIds));
        if (chunks.isEmpty()) {
            return Result.ok(new HashMap<>());
        }

        Set<Long> fileIds = chunks.stream().map(KnowledgeChunk::getFileId).collect(Collectors.toSet());
        if (fileIds.isEmpty()) {
            return Result.ok(new HashMap<>());
        }

        Map<Long, KnowledgeFile> fileMap = knowledgeFileMapper.selectList(new LambdaQueryWrapper<KnowledgeFile>()
                        .in(KnowledgeFile::getId, fileIds)
                        .eq(KnowledgeFile::getUserId, userId))
                .stream()
                .collect(Collectors.toMap(KnowledgeFile::getId, f -> f, (a, b) -> a));

        Map<Long, String> result = new HashMap<>();
        for (KnowledgeChunk chunk : chunks) {
            KnowledgeFile f = fileMap.get(chunk.getFileId());
            if (f != null) {
                result.put(chunk.getId(), f.getFileName());
            }
        }
        return Result.ok(result);
    }
}
