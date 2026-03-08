package com.minidoubao.mq;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.minidoubao.entity.KnowledgeChunk;
import com.minidoubao.entity.KnowledgeFile;
import com.minidoubao.mapper.KnowledgeChunkMapper;
import com.minidoubao.mapper.KnowledgeFileMapper;
import com.minidoubao.service.EmbeddingService;
import com.minidoubao.service.MilvusService;
import io.minio.GetObjectArgs;
import io.minio.MinioClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;

/**
 * RAG 摄入任务消费者：异步解析文件、切片、向量化并入库 Milvus
 */
@Slf4j
@Service
@RequiredArgsConstructor
@RocketMQMessageListener(
        topic = RagIngestProducer.TOPIC,
        consumerGroup = "rag-consumer-group"
)
public class RagIngestConsumer implements RocketMQListener<RagIngestMessage> {

    /**
     * 单实例串行锁：同一后端实例内仅允许一个摄入任务同时执行，避免并发触发 embedding 限流。
     */
    private static final ReentrantLock INGEST_LOCK = new ReentrantLock();

    private final KnowledgeFileMapper knowledgeFileMapper;
    private final KnowledgeChunkMapper knowledgeChunkMapper;
    private final MinioClient minioClient;
    private final EmbeddingService embeddingService;
    private final MilvusService milvusService;

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void onMessage(RagIngestMessage msg) {
        if (msg == null || msg.getFileId() == null || msg.getFileUrl() == null) {
            return;
        }

        INGEST_LOCK.lock();
        try {
            Long fileId = msg.getFileId();
            log.info("[RAG摄入] 开始处理 fileId={}, userId={} url={}", fileId, msg.getUserId(), msg.getFileUrl());

            KnowledgeFile file = knowledgeFileMapper.selectById(fileId);
            if (file == null) {
                return;
            }

            try {
                // 1. 下载并提取文本
                String text = downloadAndExtractText(file.getFileUrl(), file.getFileName());
                if (text == null || text.isBlank()) {
                    throw new IllegalStateException("文件解析内容为空");
                }

                // 2. 语义切片
                int chunkSize = 800;
                int overlap = 120;
                List<String> chunkTexts = splitWithOverlap(text, chunkSize, overlap);

                // 3. 批量写入 MySQL 并收集 ID
                List<KnowledgeChunk> chunkEntities = new ArrayList<>();
                int idx = 0;
                for (String t : chunkTexts) {
                    String trimmed = t.trim();
                    if (trimmed.isEmpty()) continue;

                    KnowledgeChunk kc = new KnowledgeChunk();
                    kc.setFileId(fileId);
                    kc.setChunkIndex(idx++);
                    kc.setContent(trimmed);
                    kc.setTokenCount(estimateTokens(trimmed));
                    knowledgeChunkMapper.insert(kc);
                    chunkEntities.add(kc);
                }

                if (chunkEntities.isEmpty()) {
                    throw new IllegalStateException("未生成有效切片");
                }

                // 4. 串行向量化（EmbeddingService 内部已做逐条调用 + 429 重试）
                log.info("[RAG摄入] 开始对 {} 个切片进行向量化...", chunkEntities.size());
                List<String> textsToEmbed = chunkEntities.stream().map(KnowledgeChunk::getContent).collect(Collectors.toList());
                List<List<Float>> vectors = embeddingService.embedBatch(textsToEmbed);

                if (vectors.size() != chunkEntities.size()) {
                    throw new RuntimeException("Embedding 数量不匹配: 预期 " + chunkEntities.size() + " 实际 " + vectors.size());
                }

                // 5. 批量写入 Milvus
                List<Long> chunkIds = chunkEntities.stream().map(KnowledgeChunk::getId).collect(Collectors.toList());
                List<Long> fileIds = chunkEntities.stream().map(it -> fileId).collect(Collectors.toList());
                milvusService.insert(chunkIds, fileIds, vectors);

                // 6. 回填 vector_id 并更新文件状态
                for (KnowledgeChunk kc : chunkEntities) {
                    knowledgeChunkMapper.update(null, new LambdaUpdateWrapper<KnowledgeChunk>()
                            .set(KnowledgeChunk::getVectorId, String.valueOf(kc.getId()))
                            .eq(KnowledgeChunk::getId, kc.getId()));
                }

                knowledgeFileMapper.update(null, new LambdaUpdateWrapper<KnowledgeFile>()
                        .set(KnowledgeFile::getStatus, 1)
                        .set(KnowledgeFile::getErrorMsg, null)
                        .eq(KnowledgeFile::getId, fileId));

                log.info("[RAG摄入] fileId={} 处理成功，共 {} 个切片入库向量库", fileId, chunkEntities.size());

            } catch (Exception e) {
                log.error("[RAG摄入] fileId={} 处理失败", fileId, e);
                knowledgeFileMapper.update(null, new LambdaUpdateWrapper<KnowledgeFile>()
                        .set(KnowledgeFile::getStatus, -1)
                        .set(KnowledgeFile::getErrorMsg, truncate(e.getMessage(), 200))
                        .eq(KnowledgeFile::getId, fileId));
            }
        } finally {
            INGEST_LOCK.unlock();
        }
    }

    private String downloadAndExtractText(String fileUrl, String fileName) throws Exception {
        String bucket = parseBucket(fileUrl);
        String objectKey = parseObjectKey(fileUrl);
        if (StringUtils.hasText(bucket) && StringUtils.hasText(objectKey)) {
            try (InputStream in = minioClient.getObject(GetObjectArgs.builder()
                    .bucket(bucket)
                    .object(objectKey)
                    .build())) {
                return extractText(in, fileName);
            } catch (Exception e) {
                log.warn("[RAG摄入] MinIO SDK 拉取失败，回退 HTTP 下载: {}", e.getMessage());
            }
        }
        try (InputStream in = new URL(fileUrl).openStream()) {
            return extractText(in, fileName);
        }
    }

    private static String parseBucket(String fileUrl) {
        try {
            URL url = new URL(fileUrl);
            String path = url.getPath();
            if (!StringUtils.hasText(path)) return null;
            if (path.startsWith("/")) path = path.substring(1);
            int idx = path.indexOf('/');
            return idx > 0 ? path.substring(0, idx) : null;
        } catch (Exception e) { return null; }
    }

    private static String parseObjectKey(String fileUrl) {
        try {
            URL url = new URL(fileUrl);
            String path = url.getPath();
            if (!StringUtils.hasText(path)) return null;
            if (path.startsWith("/")) path = path.substring(1);
            int idx = path.indexOf('/');
            if (idx <= 0 || idx >= path.length() - 1) return null;
            String key = path.substring(idx + 1);
            return java.net.URLDecoder.decode(key, java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) { return null; }
    }

    private String extractText(InputStream in, String fileName) throws Exception {
        String lower = fileName == null ? "" : fileName.toLowerCase();
        if (lower.endsWith(".pdf")) {
            try (PDDocument doc = PDDocument.load(in)) {
                PDFTextStripper stripper = new PDFTextStripper();
                return stripper.getText(doc);
            }
        }
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                sb.append(line).append('\n');
            }
        }
        return sb.toString();
    }

    private static List<String> splitWithOverlap(String text, int chunkSize, int overlap) {
        List<String> res = new ArrayList<>();
        if (text == null) return res;
        String t = text.replace("\r", "");
        int start = 0;
        int len = t.length();
        while (start < len) {
            int end = Math.min(len, start + chunkSize);
            res.add(t.substring(start, end));
            if (end == len) break;
            start = Math.max(0, end - overlap);
        }
        return res;
    }

    private static int estimateTokens(String s) {
        return s == null ? 0 : Math.max(0, (s.length() + 1) / 2);
    }

    private static String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }
}
