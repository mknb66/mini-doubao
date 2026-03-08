package com.minidoubao.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 消息表 (V8.0)，多模态数据用 JSON 存储
 */
@Data
@TableName("chat_message")
public class ChatMessage {

    @TableId(type = IdType.AUTO)
    private Long id;
    private Long sessionId;
    private String role;
    private String content;
    private String reasoningContent;
    private String msgType;
    /** JSON 数组，如 [{"type":"image","url":"..."}] */
    private String multimodalData;
    /** 扩展信息(如工具调用、RAG 检索命中、扣费明细等) */
    private String extraInfo;
    private Integer tokenUsage;
    private LocalDateTime createTime;
}
