package com.minidoubao.service;

import com.minidoubao.config.MinioConfig;
import io.minio.GetPresignedObjectUrlArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.http.Method;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.multipart.MultipartFile;

import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class MinioService {

    private final MinioClient minioClient;
    private final MinioConfig minioConfig;

    public String upload(Long userId, Long sessionId, MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("文件不能为空");
        }
        String original = file.getOriginalFilename();
        if (!StringUtils.hasText(original)) {
            original = "file";
        }

        String safeName = original.replaceAll("[^a-zA-Z0-9._-]", "_");
        String date = LocalDate.now().toString();
        String key = "u" + (userId == null ? 0 : userId)
                + "/s" + (sessionId == null ? 0 : sessionId)
                + "/" + date
                + "/" + UUID.randomUUID() + "_" + safeName;

        try (InputStream in = file.getInputStream()) {
            PutObjectArgs args = PutObjectArgs.builder()
                    .bucket(minioConfig.getBucket())
                    .object(key)
                    .stream(in, file.getSize(), -1)
                    .contentType(file.getContentType())
                    .build();
            minioClient.putObject(args);
        } catch (Exception e) {
            throw new RuntimeException("上传失败: " + e.getMessage(), e);
        }

        // 优先返回预签名 URL（给模型/外部服务访问更稳），失败则回退公开 URL
        String signed = tryBuildPresignedUrl(key, 3600);
        if (StringUtils.hasText(signed)) return signed;
        return buildPublicUrl(key);
    }

    private String tryBuildPresignedUrl(String objectKey, int expirySeconds) {
        try {
            return minioClient.getPresignedObjectUrl(
                    GetPresignedObjectUrlArgs.builder()
                            .method(Method.GET)
                            .bucket(minioConfig.getBucket())
                            .object(objectKey)
                            .expiry(expirySeconds)
                            .build()
            );
        } catch (Exception e) {
            return null;
        }
    }

    private String buildPublicUrl(String objectKey) {
        String endpoint = StringUtils.hasText(minioConfig.getPublicEndpoint())
                ? minioConfig.getPublicEndpoint()
                : minioConfig.getEndpoint();
        if (endpoint.endsWith("/")) {
            endpoint = endpoint.substring(0, endpoint.length() - 1);
        }
        String encoded = URLEncoder.encode(objectKey, StandardCharsets.UTF_8);
        // 保留路径分隔符
        encoded = encoded.replace("%2F", "/");
        return endpoint + "/" + minioConfig.getBucket() + "/" + encoded;
    }
}
