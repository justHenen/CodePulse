package com.codepulse.service.vector;

import com.codepulse.config.AiProperties;
import com.codepulse.exception.BusinessException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Qdrant 向量存储服务 REST 协议交互测试（基于 JDK 内嵌 HttpServer 验证集合创建、Payload Index、Upsert 与按版本隔离删除）。
 */
class QdrantVectorServiceTest {

    private HttpServer server;
    private QdrantVectorService qdrantVectorService;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final List<String> indexedFields = new ArrayList<>();
    private final List<JsonNode> upsertedPayloads = new ArrayList<>();
    private final List<JsonNode> deleteRequests = new ArrayList<>();
    private final List<JsonNode> searchRequests = new ArrayList<>();
    private final AtomicBoolean collectionCreated = new AtomicBoolean(false);
    private final AtomicBoolean apiKeyVerified = new AtomicBoolean(true);

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/collections/codepulse_code_chunks", exchange -> {
            String apiKey = exchange.getRequestHeaders().getFirst("api-key");
            if (!"test-qdrant-key".equals(apiKey)) {
                apiKeyVerified.set(false);
            }
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getPath();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);

            byte[] respBytes;
            int statusCode = 200;
            if ("GET".equals(method) && path.endsWith("/codepulse_code_chunks")) {
                if (!collectionCreated.get()) {
                    statusCode = 404;
                    respBytes = "{\"status\":{\"error\":\"Not found\"}}".getBytes(StandardCharsets.UTF_8);
                } else {
                    respBytes = "{\"result\":{\"config\":{\"params\":{\"vectors\":{\"size\":4}}}}}".getBytes(StandardCharsets.UTF_8);
                }
            } else if ("PUT".equals(method) && path.endsWith("/codepulse_code_chunks")) {
                collectionCreated.set(true);
                respBytes = "{\"result\":true,\"status\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
            } else if ("PUT".equals(method) && path.endsWith("/index")) {
                JsonNode node = objectMapper.readTree(body);
                indexedFields.add(node.path("field_name").asText() + ":" + node.path("field_schema").asText());
                respBytes = "{\"result\":{\"status\":\"completed\"}}".getBytes(StandardCharsets.UTF_8);
            } else if ("PUT".equals(method) && path.endsWith("/points")) {
                upsertedPayloads.add(objectMapper.readTree(body));
                respBytes = "{\"result\":{\"status\":\"completed\"}}".getBytes(StandardCharsets.UTF_8);
            } else if ("POST".equals(method) && path.endsWith("/points/delete")) {
                deleteRequests.add(objectMapper.readTree(body));
                respBytes = "{\"result\":{\"status\":\"completed\"}}".getBytes(StandardCharsets.UTF_8);
            } else if ("POST".equals(method) && path.endsWith("/points/search")) {
                searchRequests.add(objectMapper.readTree(body));
                String searchJson = """
                        {
                          "result": [
                            {
                              "id": "pt-valid-1",
                              "score": 0.9123,
                              "payload": {
                                "repoId": 42,
                                "repoKey": "owner/repo",
                                "commitSha": "newsha123456",
                                "filePath": "src/main/java/com/demo/App.java",
                                "language": "java",
                                "symbolType": "METHOD",
                                "symbolName": "run",
                                "qualifiedName": "com.demo.App#run()",
                                "signature": "public void run()",
                                "annotations": ["@Override"],
                                "calledSymbols": ["service.execute"],
                                "startLine": 10,
                                "endLine": 25,
                                "content": "public void run() { service.execute(); }"
                              }
                            },
                            {
                              "id": "pt-leaked-other-repo",
                              "score": 0.9999,
                              "payload": {
                                "repoId": 999,
                                "repoKey": "other/repo",
                                "commitSha": "newsha123456",
                                "filePath": "src/Secret.java",
                                "language": "java",
                                "symbolType": "CLASS",
                                "symbolName": "Secret",
                                "startLine": 1,
                                "endLine": 10,
                                "content": "class Secret {}"
                              }
                            }
                          ]
                        }
                        """;
                respBytes = searchJson.getBytes(StandardCharsets.UTF_8);
            } else {
                statusCode = 400;
                respBytes = "{}".getBytes(StandardCharsets.UTF_8);
            }

            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(statusCode, respBytes.length);
            exchange.getResponseBody().write(respBytes);
            exchange.close();
        });
        server.start();

        AiProperties aiProperties = new AiProperties();
        aiProperties.getQdrant().setUrl("http://127.0.0.1:" + server.getAddress().getPort());
        aiProperties.getQdrant().setApiKey("test-qdrant-key");
        aiProperties.getQdrant().setCollection("codepulse_code_chunks");

        qdrantVectorService = new QdrantVectorService(aiProperties, new OkHttpClient(), objectMapper);
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void shouldCreateCollectionPayloadIndexesUpsertPointsAndDeleteOldCommit() {
        CodeVectorPoint point = new CodeVectorPoint(
                UUID.randomUUID().toString(),
                new float[]{0.1f, 0.2f, 0.3f, 0.4f},
                42L,
                "owner/repo",
                "newsha123456",
                "src/main/java/com/demo/App.java",
                "java",
                "METHOD",
                "run",
                "com.demo.App#run()",
                "public void run()",
                List.of("@Override"),
                List.of("service.execute"),
                10,
                25,
                "public void run() { service.execute(); }"
        );

        qdrantVectorService.upsertPoints(List.of(point));

        assertThat(apiKeyVerified.get()).isTrue();
        assertThat(collectionCreated.get()).isTrue();
        assertThat(indexedFields).contains(
                "repoId:integer",
                "commitSha:keyword",
                "filePath:keyword",
                "language:keyword",
                "symbolType:keyword",
                "symbolName:keyword"
        );
        assertThat(upsertedPayloads).hasSize(1);
        JsonNode uploadedPoint = upsertedPayloads.get(0).path("points").get(0);
        assertThat(uploadedPoint.path("payload").path("repoId").asLong()).isEqualTo(42L);
        assertThat(uploadedPoint.path("payload").path("commitSha").asText()).isEqualTo("newsha123456");
        assertThat(uploadedPoint.path("payload").path("filePath").asText()).isEqualTo("src/main/java/com/demo/App.java");
        assertThat(uploadedPoint.path("payload").path("startLine").asInt()).isEqualTo(10);
        assertThat(uploadedPoint.path("payload").path("endLine").asInt()).isEqualTo(25);

        qdrantVectorService.deleteByRepoAndCommit(42L, "oldsha000000");
        assertThat(deleteRequests).hasSize(1);
        JsonNode mustFilters = deleteRequests.get(0).path("filter").path("must");
        assertThat(mustFilters).hasSize(2);
        assertThat(mustFilters.get(0).path("key").asText()).isEqualTo("repoId");
        assertThat(mustFilters.get(0).path("match").path("value").asLong()).isEqualTo(42L);
        assertThat(mustFilters.get(1).path("key").asText()).isEqualTo("commitSha");
        assertThat(mustFilters.get(1).path("match").path("value").asText()).isEqualTo("oldsha000000");
    }

    @Test
    void shouldRejectDeleteWithoutBothRepoIdAndCommitSha() {
        assertThatThrownBy(() -> qdrantVectorService.deleteByRepoAndCommit(null, "abc"))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> qdrantVectorService.deleteByRepoAndCommit(1L, " "))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void shouldSearchScopedWithPreFilteringAndDiscardCrossScopeHits() {
        List<QdrantSearchHit> hits = qdrantVectorService.searchScoped(
                42L,
                "newsha123456",
                new float[]{0.1f, 0.2f, 0.3f, 0.4f},
                10,
                "java"
        );

        assertThat(searchRequests).hasSize(1);
        JsonNode must = searchRequests.get(0).path("filter").path("must");
        assertThat(must).hasSize(3);
        assertThat(must.get(0).path("key").asText()).isEqualTo("repoId");
        assertThat(must.get(0).path("match").path("value").asLong()).isEqualTo(42L);
        assertThat(must.get(1).path("key").asText()).isEqualTo("commitSha");
        assertThat(must.get(1).path("match").path("value").asText()).isEqualTo("newsha123456");
        assertThat(must.get(2).path("key").asText()).isEqualTo("language");
        assertThat(must.get(2).path("match").path("value").asText()).isEqualTo("java");

        // 防御性二次隔离应丢弃 repoId=999 的越界数据，仅保留 repoId=42
        assertThat(hits).hasSize(1);
        assertThat(hits.get(0).pointId()).isEqualTo("pt-valid-1");
        assertThat(hits.get(0).score()).isEqualTo(0.9123d);
        assertThat(hits.get(0).annotations()).containsExactly("@Override");
    }

    @Test
    void shouldRejectSearchWithoutIsolationScope() {
        assertThatThrownBy(() -> qdrantVectorService.searchScoped(null, "sha", new float[]{0.1f}, 5, null))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> qdrantVectorService.searchScoped(1L, " ", new float[]{0.1f}, 5, null))
                .isInstanceOf(BusinessException.class);
    }
}
