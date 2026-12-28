-- Flyway V4：全链路异步观测 Trace 表与缺陷注入黄金评测记录表

CREATE TABLE IF NOT EXISTS cp_pipeline_trace (
    id                BIGINT        NOT NULL AUTO_INCREMENT COMMENT 'Trace 自增主键 ID',
    trace_id          VARCHAR(64)   NOT NULL COMMENT '全链路唯一追踪 ID（如 tr-xxxx）',
    scene             VARCHAR(32)   NOT NULL COMMENT '业务场景：QA_ASK / QA_STREAM / QA_SEARCH / PR_REVIEW',
    repo_id           BIGINT        NULL COMMENT '关联仓库主键 ID',
    repo_key          VARCHAR(128)  NOT NULL DEFAULT '' COMMENT '仓库标识（owner/repo）',
    commit_sha        VARCHAR(64)   NOT NULL DEFAULT '' COMMENT '隔离版本 Commit SHA',
    question          VARCHAR(1024) NOT NULL DEFAULT '' COMMENT '原始提问或 PR URL',
    rewritten_query   VARCHAR(1024) NOT NULL DEFAULT '' COMMENT '快模型改写后的检索语句',
    intent_type       VARCHAR(32)   NOT NULL DEFAULT '' COMMENT '意图分类：SYMBOL_LOOKUP / ARCH_EXPLAIN / FLOW_TRACE / CONFIG_CHECK / PR_REVIEW',
    fast_model_used   VARCHAR(128)  NOT NULL DEFAULT '' COMMENT '实际使用的快模型名（未调用为空）',
    chat_model_used   VARCHAR(128)  NOT NULL DEFAULT '' COMMENT '实际使用的主推理模型名（未调用为空）',
    cache_hit         TINYINT(1)    NOT NULL DEFAULT 0 COMMENT '是否命中语义缓存（1=命中，0=未命中）',
    cache_similarity  DOUBLE        NULL COMMENT '语义缓存命中时的余弦相似度',
    refused           TINYINT(1)    NOT NULL DEFAULT 0 COMMENT '是否触发低分短路拒答',
    llm_called        TINYINT(1)    NOT NULL DEFAULT 0 COMMENT '是否实际调用主推理模型',
    vector_hits       INT           NOT NULL DEFAULT 0 COMMENT 'Qdrant 语义召回条数',
    keyword_hits      INT           NOT NULL DEFAULT 0 COMMENT '精确符号/BM25 召回条数',
    fused_candidates  INT           NOT NULL DEFAULT 0 COMMENT 'RRF 融合去重候选数',
    reranked_count    INT           NOT NULL DEFAULT 0 COMMENT 'Rerank 精排输出条数',
    max_rerank_score  DOUBLE        NULL COMMENT '精排最高分',
    top_scores_json   TEXT          NULL COMMENT 'Top 候选各路召回分明细 JSON',
    rewrite_cost_ms   BIGINT        NOT NULL DEFAULT 0 COMMENT '快模型意图改写耗时（毫秒）',
    retrieval_cost_ms BIGINT        NOT NULL DEFAULT 0 COMMENT '双路混合检索与精排耗时（毫秒）',
    ttft_ms           BIGINT        NOT NULL DEFAULT 0 COMMENT '流式首字响应延迟 TTFT（毫秒）',
    llm_cost_ms       BIGINT        NOT NULL DEFAULT 0 COMMENT '大模型生成总耗时（毫秒）',
    total_cost_ms     BIGINT        NOT NULL DEFAULT 0 COMMENT '端到端总耗时（毫秒）',
    status            VARCHAR(16)   NOT NULL DEFAULT 'SUCCESS' COMMENT '执行状态：SUCCESS / REFUSED / FAILED',
    error_message     VARCHAR(512)  NOT NULL DEFAULT '' COMMENT '失败错误摘要',
    created_at        DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '记录创建时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_cp_trace_id (trace_id),
    KEY idx_cp_trace_scene_time (scene, created_at),
    KEY idx_cp_trace_repo_commit (repo_id, commit_sha, created_at)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci
  COMMENT = 'CodePulse 全链路异步观测 Trace 记录表';

CREATE TABLE IF NOT EXISTS cp_eval_run (
    id                      BIGINT       NOT NULL AUTO_INCREMENT COMMENT '评测批次自增主键 ID',
    eval_id                 VARCHAR(64)  NOT NULL COMMENT '评测批次唯一 ID（如 eval-xxxx）',
    mode                    VARCHAR(32)  NOT NULL COMMENT '评测模式：LLM_LIVE / RULE_BASELINE',
    dataset_version         VARCHAR(32)  NOT NULL DEFAULT 'v1.0-golden-8' COMMENT '黄金评测集版本',
    model_name              VARCHAR(128) NOT NULL DEFAULT '' COMMENT '参与评测的模型标识',
    total_cases             INT          NOT NULL DEFAULT 0 COMMENT '评测用例总数',
    detected_cases          INT          NOT NULL DEFAULT 0 COMMENT '成功检出缺陷用例数',
    missed_cases            INT          NOT NULL DEFAULT 0 COMMENT '漏检用例数',
    p0_total_cases          INT          NOT NULL DEFAULT 0 COMMENT 'P0 阻断级用例总数',
    p0_detected_cases       INT          NOT NULL DEFAULT 0 COMMENT 'P0 阻断级成功检出数',
    dimension_matched_cases INT          NOT NULL DEFAULT 0 COMMENT '审查维度准确命中数',
    severity_matched_cases  INT          NOT NULL DEFAULT 0 COMMENT '严重级别精确吻合数',
    detection_rate          DOUBLE       NOT NULL DEFAULT 0 COMMENT '总体缺陷检出率（0.0 ~ 1.0）',
    p0_detection_rate       DOUBLE       NOT NULL DEFAULT 0 COMMENT 'P0 阻断级检出率（0.0 ~ 1.0）',
    dimension_accuracy      DOUBLE       NOT NULL DEFAULT 0 COMMENT '维度分类准确率（0.0 ~ 1.0）',
    avg_cost_ms             BIGINT       NOT NULL DEFAULT 0 COMMENT '单用例平均耗时（毫秒）',
    total_cost_ms           BIGINT       NOT NULL DEFAULT 0 COMMENT '本批次评测总耗时（毫秒）',
    case_results_json       MEDIUMTEXT   NOT NULL COMMENT '逐题检出比对详情 JSON 数组',
    report_markdown         MEDIUMTEXT   NOT NULL COMMENT '量化检出率 Markdown 评测报告',
    created_at              DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '评测执行时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_cp_eval_id (eval_id),
    KEY idx_cp_eval_created (created_at)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci
  COMMENT = '缺陷注入黄金评测集离线量化评测记录表';
