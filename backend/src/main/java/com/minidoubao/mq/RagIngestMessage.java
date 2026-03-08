package com.minidoubao.mq;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serializable;

/**
 * RAG 知识库摄入任务消息
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class RagIngestMessage implements Serializable {
    private Long fileId;
    private Long userId;
    private String fileUrl;
}
