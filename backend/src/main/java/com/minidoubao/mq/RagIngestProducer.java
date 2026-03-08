package com.minidoubao.mq;

import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.stereotype.Service;

import org.apache.rocketmq.spring.core.RocketMQTemplate;

/**
 * RAG 摄入任务生产者：上传成功后投递异步解析任务
 */
@Service
@RequiredArgsConstructor
public class RagIngestProducer {

    public static final String TOPIC = "rag-ingest-topic";

    private final RocketMQTemplate rocketMQTemplate;

    @Value("${rocketmq.producer.group:rag-producer-group}")
    private String producerGroup;

    public void send(RagIngestMessage msg) {
        // 显式设置超时时间，避免默认 3s 在网络抖动时频繁超时
        rocketMQTemplate.syncSend(TOPIC, MessageBuilder.withPayload(msg).build(), 10000);
    }
}
