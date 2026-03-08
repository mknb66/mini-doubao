package com.minidoubao.service;

import com.minidoubao.config.MilvusConfig;
import io.milvus.client.MilvusServiceClient;
import io.milvus.grpc.DataType;
import io.milvus.grpc.MutationResult;
import io.milvus.grpc.SearchResults;
import io.milvus.param.IndexType;
import io.milvus.param.MetricType;
import io.milvus.param.R;
import io.milvus.param.RpcStatus;
import io.milvus.param.collection.*;
import io.milvus.param.dml.InsertParam;
import io.milvus.param.dml.SearchParam;
import io.milvus.param.index.CreateIndexParam;
import io.milvus.response.DescCollResponseWrapper;
import io.milvus.response.SearchResultsWrapper;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor
public class MilvusService {

    private final MilvusServiceClient milvusClient;
    private final MilvusConfig milvusConfig;

    private static final String ID_FIELD = "chunk_id";
    private static final String VECTOR_FIELD = "vector";
    private static final String FILE_ID_FIELD = "file_id";
    private static final Integer VECTOR_DIM = 2048;

    @PostConstruct
    public void init() {
        String collectionName = milvusConfig.getCollectionName();
        try {
            // 1. 检查 Collection 是否存在
            R<Boolean> hasR = milvusClient.hasCollection(HasCollectionParam.newBuilder()
                    .withCollectionName(collectionName)
                    .build());
            
            if (hasR.getStatus() != R.Status.Success.getCode()) {
                log.error("检查 Milvus Collection 失败: {}", hasR.getMessage());
                return;
            }

            if (!hasR.getData()) {
                log.info("Milvus Collection {} 不存在，开始创建...", collectionName);
                createCollection(collectionName);
                createIndex(collectionName);
            }
            
            // 2. 加载 Collection
            milvusClient.loadCollection(LoadCollectionParam.newBuilder()
                    .withCollectionName(collectionName)
                    .build());
            log.info("Milvus Collection {} 加载成功", collectionName);
            
        } catch (Exception e) {
            log.error("Milvus 初始化异常", e);
        }
    }

    private void createCollection(String collectionName) {
        FieldType idField = FieldType.newBuilder()
                .withName(ID_FIELD)
                .withDataType(DataType.Int64)
                .withPrimaryKey(true)
                .withAutoID(false)
                .build();

        FieldType fileIdField = FieldType.newBuilder()
                .withName(FILE_ID_FIELD)
                .withDataType(DataType.Int64)
                .build();

        FieldType vectorField = FieldType.newBuilder()
                .withName(VECTOR_FIELD)
                .withDataType(DataType.FloatVector)
                .withDimension(VECTOR_DIM)
                .build();

        CreateCollectionParam createParam = CreateCollectionParam.newBuilder()
                .withCollectionName(collectionName)
                .withDescription("Mini-Doubao Knowledge Chunks")
                .addFieldType(idField)
                .addFieldType(fileIdField)
                .addFieldType(vectorField)
                .build();

        R<RpcStatus> response = milvusClient.createCollection(createParam);
        if (response.getStatus() != R.Status.Success.getCode()) {
            throw new RuntimeException("创建 Milvus Collection 失败: " + response.getMessage());
        }
    }

    private void createIndex(String collectionName) {
        milvusClient.createIndex(CreateIndexParam.newBuilder()
                .withCollectionName(collectionName)
                .withFieldName(VECTOR_FIELD)
                .withIndexType(IndexType.HNSW)
                .withMetricType(MetricType.COSINE)
                .withExtraParam("{\"M\": 16, \"efConstruction\": 64}")
                .build());
    }

    /**
     * 批量插入向量
     */
    public void insert(List<Long> chunkIds, List<Long> fileIds, List<List<Float>> vectors) {
        List<InsertParam.Field> fields = new ArrayList<>();
        fields.add(new InsertParam.Field(ID_FIELD, chunkIds));
        fields.add(new InsertParam.Field(FILE_ID_FIELD, fileIds));
        fields.add(new InsertParam.Field(VECTOR_FIELD, vectors));

        InsertParam insertParam = InsertParam.newBuilder()
                .withCollectionName(milvusConfig.getCollectionName())
                .withFields(fields)
                .build();

        R<MutationResult> response = milvusClient.insert(insertParam);
        if (response.getStatus() != R.Status.Success.getCode()) {
            throw new RuntimeException("Milvus 插入失败: " + response.getMessage());
        }
    }

    /**
     * 向量搜索 Top-K
     */
    public List<Long> search(List<Float> queryVector, int topK) {
        SearchParam searchParam = SearchParam.newBuilder()
                .withCollectionName(milvusConfig.getCollectionName())
                .withMetricType(MetricType.COSINE)
                .withOutFields(Collections.singletonList(ID_FIELD))
                .withTopK(topK)
                .withVectors(Collections.singletonList(queryVector))
                .withVectorFieldName(VECTOR_FIELD)
                .withParams("{\"ef\": 64}")
                .build();

        R<SearchResults> response = milvusClient.search(searchParam);
        if (response.getStatus() != R.Status.Success.getCode()) {
            log.error("Milvus 搜索失败: {}", response.getMessage());
            return Collections.emptyList();
        }

        SearchResultsWrapper wrapper = new SearchResultsWrapper(response.getData().getResults());
        List<SearchResultsWrapper.IDScore> scores = wrapper.getIDScore(0);
        
        List<Long> ids = new ArrayList<>();
        for (SearchResultsWrapper.IDScore score : scores) {
            ids.add((Long) score.getLongID());
        }
        return ids;
    }
}
