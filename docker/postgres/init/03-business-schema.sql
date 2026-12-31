-- ============================================================
-- UCT8086-AI 业务真相表初始化脚本（PostgreSQL 16）
-- ------------------------------------------------------------
-- 原 MySQL docker/mysql/init/init.sql（含 migration_add_*）全部表/列/索引/唯一约束
-- 迁移为 PostgreSQL 方言，保留原表名、字段名、ID 语义与约束语义：
--   - BIGINT AUTO_INCREMENT -> BIGSERIAL（主键/自增序列；数据迁移后重置序列）
--   - DATETIME(3)           -> TIMESTAMP(3)（LocalDateTime 语义，不带时区）
--   - TINYINT(1) 布尔列     -> BOOLEAN
--   - LONG/TEXT             -> TEXT
--   - UNIQUE KEY / KEY      -> UNIQUE 约束 / CREATE INDEX IF NOT EXISTS
--   - FULLTEXT ngram        -> pg_trgm GIN 表达式索引（中文/英文关键词模糊检索）
--   - 标识符不加反引号（collection 等列名在 PostgreSQL 中合法）
--
-- 幂等：所有 CREATE TABLE/INDEX 均带 IF NOT EXISTS，可重复执行；
--      已有数据卷执行：docker/postgres/migrate.sh 或按序执行本目录 01~04 脚本。
-- 说明：test_case 为历史遗留空表（代码未使用），保留以与源 MySQL 表清单完全对齐。
-- ============================================================

-- ------------------------------------------------------------
-- 1. 会话表
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS harness_session (
    id            VARCHAR(64)  NOT NULL,
    user_id       BIGINT       NOT NULL DEFAULT 0,
    name          VARCHAR(200),
    created_at    TIMESTAMP(3),
    updated_at    TIMESTAMP(3),
    message_count INTEGER      NOT NULL DEFAULT 0,
    internal      BOOLEAN      NOT NULL DEFAULT FALSE,
    state_json    TEXT,
    PRIMARY KEY (id)
);
-- NOTE: PostgreSQL index names are schema-global (unlike MySQL per-table names),
-- so repeated MySQL index names are table-qualified while preserving the same
-- indexed columns/semantics.
CREATE INDEX IF NOT EXISTS idx_session_user_id ON harness_session (user_id);
CREATE INDEX IF NOT EXISTS idx_session_updated_at ON harness_session (updated_at);
COMMENT ON TABLE harness_session IS 'AI会话表';
COMMENT ON COLUMN harness_session.internal IS '内部会话(子代理派生,会话列表不显示)';
COMMENT ON COLUMN harness_session.state_json IS '结构化会话状态(JSON, 多轮改写用)';

-- ------------------------------------------------------------
-- 2. 会话消息表
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS harness_message (
    id              BIGSERIAL    PRIMARY KEY,
    user_id         BIGINT       NOT NULL DEFAULT 0,
    session_id      VARCHAR(64)  NOT NULL,
    role            VARCHAR(20)  NOT NULL,
    content         TEXT,
    tool_calls_json TEXT,
    tool_call_id    VARCHAR(128),
    created_at      TIMESTAMP(3)
);
CREATE INDEX IF NOT EXISTS idx_message_user_id ON harness_message (user_id);
CREATE INDEX IF NOT EXISTS idx_message_session_id ON harness_message (session_id);
CREATE INDEX IF NOT EXISTS idx_message_created_at ON harness_message (created_at);
COMMENT ON TABLE harness_message IS 'AI会话消息表';

-- ------------------------------------------------------------
-- 3. 用户表
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS auth_user (
    id            BIGSERIAL    PRIMARY KEY,
    username      VARCHAR(64)  NOT NULL,
    password_hash VARCHAR(128) NOT NULL,
    display_name  VARCHAR(128),
    enabled       BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at    TIMESTAMP(3),
    updated_at    TIMESTAMP(3),
    CONSTRAINT uk_username UNIQUE (username)
);
-- 保留原 MySQL utf8mb4_unicode_ci 的「用户名大小写不敏感唯一」语义
CREATE UNIQUE INDEX IF NOT EXISTS uk_username_lower ON auth_user (LOWER(username));
COMMENT ON TABLE auth_user IS '用户表';

-- ------------------------------------------------------------
-- 4. 角色表
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS auth_role (
    id          BIGSERIAL    PRIMARY KEY,
    name        VARCHAR(64)  NOT NULL,
    description VARCHAR(255),
    CONSTRAINT uk_role_name UNIQUE (name)
);
COMMENT ON TABLE auth_role IS '角色表';

-- ------------------------------------------------------------
-- 5. 用户-角色关联表
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS auth_user_role (
    user_id BIGINT NOT NULL,
    role_id BIGINT NOT NULL,
    PRIMARY KEY (user_id, role_id)
);
COMMENT ON TABLE auth_user_role IS '用户-角色关联表';

-- ------------------------------------------------------------
-- 6. 记忆表（用户隔离；v1 扩展字段）
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS harness_memory (
    id                VARCHAR(64)  NOT NULL,
    user_id           BIGINT       NOT NULL,
    category          VARCHAR(64)  NOT NULL,
    content           TEXT,
    created_at        TIMESTAMP(3),
    updated_at        TIMESTAMP(3),
    scope_type        VARCHAR(16)  NOT NULL DEFAULT 'user',
    scope_id          VARCHAR(128) NOT NULL DEFAULT '',
    kind              VARCHAR(16)  NOT NULL DEFAULT 'fact',
    status            VARCHAR(16)  NOT NULL DEFAULT 'active',
    source_type       VARCHAR(24)  NOT NULL DEFAULT 'user_stated',
    source_ref        VARCHAR(255),
    importance        SMALLINT     NOT NULL DEFAULT 3,
    verified          BOOLEAN      NOT NULL DEFAULT FALSE,
    confidence        NUMERIC(4,3),
    supersedes_id     VARCHAR(64),
    content_hash      CHAR(64),
    access_count      INTEGER      NOT NULL DEFAULT 0,
    last_accessed_at  TIMESTAMP(3),
    valid_from        TIMESTAMP(3),
    valid_to          TIMESTAMP(3),
    deleted_at        TIMESTAMP(3),
    PRIMARY KEY (id)
);
CREATE INDEX IF NOT EXISTS idx_user_category ON harness_memory (user_id, category);
CREATE INDEX IF NOT EXISTS idx_user_status ON harness_memory (user_id, status);
CREATE INDEX IF NOT EXISTS idx_hash ON harness_memory (user_id, content_hash);
CREATE INDEX IF NOT EXISTS idx_user_kind ON harness_memory (user_id, kind);
CREATE INDEX IF NOT EXISTS idx_memory_user_id ON harness_memory (user_id);
COMMENT ON TABLE harness_memory IS 'AI记忆表';

-- ------------------------------------------------------------
-- 7. 记忆变更历史表（append-only）
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS harness_memory_history (
    id          BIGSERIAL    PRIMARY KEY,
    memory_id   VARCHAR(64),
    user_id     BIGINT       NOT NULL,
    action      VARCHAR(16)  NOT NULL,
    before_json TEXT,
    after_json  TEXT,
    actor       VARCHAR(32)  NOT NULL,
    session_id  VARCHAR(64),
    reason      VARCHAR(255),
    undoable    BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at  TIMESTAMP(3)
);
CREATE INDEX IF NOT EXISTS idx_user_memory ON harness_memory_history (user_id, memory_id);
CREATE INDEX IF NOT EXISTS idx_user_created_at ON harness_memory_history (user_id, created_at);
COMMENT ON TABLE harness_memory_history IS 'AI记忆变更历史表';

-- ------------------------------------------------------------
-- 8. 成本使用明细表
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS cost_usage (
    id             BIGSERIAL     PRIMARY KEY,
    user_id        BIGINT        NOT NULL,
    session_id     VARCHAR(64)   NOT NULL,
    input_tokens   BIGINT        NOT NULL DEFAULT 0,
    output_tokens  BIGINT        NOT NULL DEFAULT 0,
    total_tokens   BIGINT        NOT NULL DEFAULT 0,
    cost           NUMERIC(20,6) NOT NULL DEFAULT 0,
    created_at     TIMESTAMP(3)
);
CREATE INDEX IF NOT EXISTS idx_cost_user_id ON cost_usage (user_id);
CREATE INDEX IF NOT EXISTS idx_cost_user_session ON cost_usage (user_id, session_id);
CREATE INDEX IF NOT EXISTS idx_cost_created_at ON cost_usage (created_at);
COMMENT ON TABLE cost_usage IS 'AI成本使用明细表';

-- ------------------------------------------------------------
-- 9. 用户技能表
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS harness_skill (
    id              BIGSERIAL    PRIMARY KEY,
    user_id         BIGINT       NOT NULL,
    name            VARCHAR(128) NOT NULL,
    description     VARCHAR(512),
    content         TEXT,
    metadata_json   TEXT,
    when_to_use     TEXT,
    when_not_to_use TEXT,
    category        VARCHAR(128),
    subcategory     VARCHAR(128),
    created_at      TIMESTAMP(3),
    updated_at      TIMESTAMP(3),
    CONSTRAINT uk_user_skill UNIQUE (user_id, name)
);
CREATE INDEX IF NOT EXISTS idx_skill_user_id ON harness_skill (user_id);
COMMENT ON TABLE harness_skill IS 'AI用户技能表';

-- ------------------------------------------------------------
-- 10. 知识库文档表（RAG 真相源：文档级元数据/权限/状态）
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS harness_knowledge_document (
    id            VARCHAR(64)  NOT NULL,
    owner_user_id BIGINT,
    visibility    VARCHAR(16)  NOT NULL DEFAULT 'shared',
    collection    VARCHAR(128),
    title         VARCHAR(255),
    source_type   VARCHAR(24)  NOT NULL DEFAULT 'text',
    source_ref    VARCHAR(512),
    mime_type     VARCHAR(128),
    content       TEXT,
    content_hash  CHAR(64)     NOT NULL,
    version       INTEGER      NOT NULL DEFAULT 1,
    status        VARCHAR(16)  NOT NULL DEFAULT 'active',
    chunk_count   INTEGER      NOT NULL DEFAULT 0,
    created_at    TIMESTAMP(3) NOT NULL,
    updated_at    TIMESTAMP(3),
    deleted_at    TIMESTAMP(3),
    PRIMARY KEY (id)
);
CREATE INDEX IF NOT EXISTS idx_kdoc_owner_status ON harness_knowledge_document (owner_user_id, status);
CREATE INDEX IF NOT EXISTS idx_kdoc_visibility_collection ON harness_knowledge_document (visibility, collection);
CREATE INDEX IF NOT EXISTS idx_kdoc_hash ON harness_knowledge_document (owner_user_id, content_hash);
COMMENT ON TABLE harness_knowledge_document IS 'AI知识库文档表';

-- ------------------------------------------------------------
-- 11. 知识库分块表（child 才向量化；parent 仅作 Small-to-Big 上下文）
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS harness_knowledge_chunk (
    id                VARCHAR(64)  NOT NULL,
    document_id       VARCHAR(64)  NOT NULL,
    owner_user_id     BIGINT,
    chunk_index       INTEGER      NOT NULL,
    parent_id         VARCHAR(64),
    level             VARCHAR(16)  NOT NULL DEFAULT 'child',
    content           TEXT         NOT NULL,
    content_hash      CHAR(64)     NOT NULL,
    char_count        INTEGER      NOT NULL,
    token_estimate    INTEGER,
    title             VARCHAR(255),
    section_path      VARCHAR(512),
    metadata_json     TEXT,
    embedding_model   VARCHAR(128),
    embedding_version VARCHAR(32),
    status            VARCHAR(16)  NOT NULL DEFAULT 'active',
    created_at        TIMESTAMP(3) NOT NULL,
    updated_at        TIMESTAMP(3),
    PRIMARY KEY (id)
);
CREATE INDEX IF NOT EXISTS idx_kchunk_document ON harness_knowledge_chunk (document_id, chunk_index);
CREATE INDEX IF NOT EXISTS idx_kchunk_parent ON harness_knowledge_chunk (parent_id);
-- 替代 MySQL FULLTEXT(ngram)：pg_trgm GIN 表达式索引，支持中文/英文子串与相似度检索
CREATE INDEX IF NOT EXISTS ft_kchunk_content
    ON harness_knowledge_chunk
    USING gin (LOWER(COALESCE(title, '') || ' ' || COALESCE(content, '')) gin_trgm_ops);
COMMENT ON TABLE harness_knowledge_chunk IS 'AI知识库分块表';

-- ------------------------------------------------------------
-- 12. LLM Wiki 预编译页表（派生层；源文档变更时置 stale）
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS harness_knowledge_wiki (
    id               VARCHAR(64)  NOT NULL,
    owner_user_id    BIGINT,
    visibility       VARCHAR(16)  NOT NULL DEFAULT 'shared',
    collection       VARCHAR(128),
    title            VARCHAR(255) NOT NULL,
    topic            VARCHAR(255),
    summary          TEXT,
    content          TEXT         NOT NULL,
    source_refs_json TEXT         NOT NULL,
    status           VARCHAR(16)  NOT NULL DEFAULT 'active',
    version          INTEGER      NOT NULL DEFAULT 1,
    last_built_at    TIMESTAMP(3),
    created_at       TIMESTAMP(3) NOT NULL,
    updated_at       TIMESTAMP(3) NOT NULL,
    PRIMARY KEY (id)
);
CREATE INDEX IF NOT EXISTS idx_kwiki_scope ON harness_knowledge_wiki (owner_user_id, status, visibility);
CREATE INDEX IF NOT EXISTS idx_kwiki_collection ON harness_knowledge_wiki (collection, status);
CREATE INDEX IF NOT EXISTS ft_kwiki
    ON harness_knowledge_wiki
    USING gin (LOWER(COALESCE(title, '') || ' ' || COALESCE(topic, '') || ' '
                     || COALESCE(summary, '') || ' ' || COALESCE(content, '')) gin_trgm_ops);
COMMENT ON TABLE harness_knowledge_wiki IS 'AI知识库LLM Wiki表';

-- ------------------------------------------------------------
-- 13. 全流程 Trace 事件表（append-only）
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS harness_trace_event (
    id              BIGSERIAL    PRIMARY KEY,
    trace_id        VARCHAR(64)  NOT NULL,
    span_id         VARCHAR(64)  NOT NULL,
    parent_span_id  VARCHAR(64),
    user_id         BIGINT,
    session_id      VARCHAR(64),
    stage           VARCHAR(64)  NOT NULL,
    name            VARCHAR(128),
    status          VARCHAR(16)  NOT NULL DEFAULT 'ok',
    duration_ms     BIGINT,
    attributes_json TEXT,
    created_at      TIMESTAMP(3) NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_trace ON harness_trace_event (trace_id, id);
CREATE INDEX IF NOT EXISTS idx_session_time ON harness_trace_event (session_id, created_at);
CREATE INDEX IF NOT EXISTS idx_user_time ON harness_trace_event (user_id, created_at);
CREATE INDEX IF NOT EXISTS idx_stage_time ON harness_trace_event (stage, created_at);
COMMENT ON TABLE harness_trace_event IS 'AI全流程Trace事件表';

-- ------------------------------------------------------------
-- 14. Agent 评测体系 V1 表（eval_run / eval_trial）
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS eval_run (
    id              VARCHAR(36)  PRIMARY KEY,
    suite_id        VARCHAR(128) NOT NULL,
    suite_version   INTEGER      NOT NULL DEFAULT 1,
    suite_hash      VARCHAR(64),
    name            VARCHAR(200),
    note            VARCHAR(1000),
    status          VARCHAR(16)  NOT NULL DEFAULT 'PENDING',
    epochs          INTEGER      NOT NULL DEFAULT 1,
    planned_trials  INTEGER      NOT NULL DEFAULT 0,
    pass_count      INTEGER      NOT NULL DEFAULT 0,
    fail_count      INTEGER      NOT NULL DEFAULT 0,
    error_count     INTEGER      NOT NULL DEFAULT 0,
    limit_count     INTEGER      NOT NULL DEFAULT 0,
    unscored_count  INTEGER      NOT NULL DEFAULT 0,
    cancelled_count INTEGER      NOT NULL DEFAULT 0,
    excluded_count  INTEGER      NOT NULL DEFAULT 0,
    zeroed_count    INTEGER      NOT NULL DEFAULT 0,
    metrics_json    TEXT,
    slices_json     TEXT,
    gate_json       TEXT,
    manifest_json   TEXT,
    baseline_run_id VARCHAR(36),
    experiment_id   VARCHAR(36),
    experiment_name VARCHAR(200),
    variant_name    VARCHAR(64),
    created_by      BIGINT,
    error_message   TEXT,
    started_at      TIMESTAMP(3),
    finished_at     TIMESTAMP(3),
    created_at      TIMESTAMP(3) NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_eval_run_suite_created ON eval_run (suite_id, created_at);
CREATE INDEX IF NOT EXISTS idx_eval_run_status_created ON eval_run (status, created_at);
CREATE INDEX IF NOT EXISTS idx_eval_run_created ON eval_run (created_at);
CREATE INDEX IF NOT EXISTS idx_eval_run_experiment ON eval_run (experiment_id);
COMMENT ON TABLE eval_run IS 'Agent评测运行表';

CREATE TABLE IF NOT EXISTS eval_trial (
    id            VARCHAR(36)  PRIMARY KEY,
    run_id        VARCHAR(36)  NOT NULL,
    case_id       VARCHAR(128) NOT NULL,
    case_version  INTEGER      NOT NULL DEFAULT 1,
    epoch         INTEGER      NOT NULL DEFAULT 1,
    verdict       VARCHAR(24)  NOT NULL,
    trace_id      VARCHAR(64),
    session_id    VARCHAR(64),
    resolved_query TEXT,
    final_output  TEXT,
    evidence_json TEXT,
    scores_json   TEXT,
    duration_ms   BIGINT,
    input_tokens  BIGINT,
    output_tokens BIGINT,
    cost          DOUBLE PRECISION,
    error_message TEXT,
    retry_count   INTEGER      NOT NULL DEFAULT 0,
    started_at    TIMESTAMP(3),
    finished_at   TIMESTAMP(3),
    created_at    TIMESTAMP(3) NOT NULL,
    CONSTRAINT uk_eval_trial_run_case_epoch UNIQUE (run_id, case_id, epoch)
);
CREATE INDEX IF NOT EXISTS idx_eval_trial_run ON eval_trial (run_id);
CREATE INDEX IF NOT EXISTS idx_eval_trial_verdict ON eval_trial (verdict);
CREATE INDEX IF NOT EXISTS idx_eval_trial_case ON eval_trial (case_id);
COMMENT ON TABLE eval_trial IS 'Agent评测Trial记录表';

-- ------------------------------------------------------------
-- 15. MCP 服务器配置表（按 user_id 隔离）
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS harness_mcp_server (
    id          VARCHAR(64)   PRIMARY KEY,
    user_id     BIGINT        NOT NULL,
    name        VARCHAR(200)  NOT NULL,
    type        VARCHAR(32)   NOT NULL DEFAULT 'streamable-http',
    command     VARCHAR(1000),
    args_json   TEXT,
    url         VARCHAR(1000),
    enabled     BOOLEAN       NOT NULL DEFAULT TRUE,
    created_at  TIMESTAMP(3)  NOT NULL,
    updated_at  TIMESTAMP(3)  NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_mcp_server_user ON harness_mcp_server (user_id);
CREATE INDEX IF NOT EXISTS idx_mcp_server_user_name ON harness_mcp_server (user_id, name);
COMMENT ON TABLE harness_mcp_server IS 'MCP服务器配置表';

-- ------------------------------------------------------------
-- 16. 评测自定义/回灌用例表
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS eval_custom_case (
    suite_id          VARCHAR(128) NOT NULL,
    case_id           VARCHAR(128) NOT NULL,
    version           INTEGER      NOT NULL DEFAULT 1,
    case_json         TEXT         NOT NULL,
    enabled           BOOLEAN      NOT NULL DEFAULT TRUE,
    source_trace_id   VARCHAR(64),
    source_session_id VARCHAR(64),
    source_trial_id   VARCHAR(36),
    created_by        BIGINT,
    created_at        TIMESTAMP(3) NOT NULL,
    updated_at        TIMESTAMP(3) NOT NULL,
    PRIMARY KEY (suite_id, case_id)
);
CREATE INDEX IF NOT EXISTS idx_eval_custom_case_updated ON eval_custom_case (updated_at);
COMMENT ON TABLE eval_custom_case IS '评测自定义/回灌用例表';

-- ------------------------------------------------------------
-- 17. 评测 Canary 事件与告警记录表
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS eval_canary_event (
    id                 BIGSERIAL    PRIMARY KEY,
    run_id             VARCHAR(36),
    suite_id           VARCHAR(128) NOT NULL,
    triggered_by       VARCHAR(16)  NOT NULL,
    alert_triggered    BOOLEAN      NOT NULL DEFAULT FALSE,
    alert_reasons_json TEXT,
    webhook_status     VARCHAR(24),
    webhook_error      VARCHAR(500),
    pass_at1           DOUBLE PRECISION,
    gate_passed        BOOLEAN,
    created_at         TIMESTAMP(3) NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_eval_canary_event_time ON eval_canary_event (created_at);
CREATE INDEX IF NOT EXISTS idx_eval_canary_event_run ON eval_canary_event (run_id);
COMMENT ON TABLE eval_canary_event IS '评测Canary事件与告警记录';

-- ------------------------------------------------------------
-- 18. 工具调用日志 / 副作用幂等 journal 表
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS harness_tool_invocation (
    id              BIGSERIAL    PRIMARY KEY,
    request_id      VARCHAR(128),
    run_id          VARCHAR(64),
    session_id      VARCHAR(64),
    user_id         BIGINT       NOT NULL DEFAULT 0,
    tool_call_id    VARCHAR(128),
    tool_name       VARCHAR(128) NOT NULL,
    category        VARCHAR(32),
    status          VARCHAR(16)  NOT NULL,
    error_type      VARCHAR(32),
    idempotency_key VARCHAR(128) NOT NULL,
    arguments_hash  VARCHAR(64)  NOT NULL,
    arguments_json  TEXT,
    result_text     TEXT,
    attempts        INTEGER      NOT NULL DEFAULT 0,
    started_at      TIMESTAMP(3) NOT NULL,
    finished_at     TIMESTAMP(3),
    duration_ms     BIGINT,
    CONSTRAINT uk_tool_invocation_idem UNIQUE (user_id, idempotency_key)
);
CREATE INDEX IF NOT EXISTS idx_tool_invocation_run ON harness_tool_invocation (run_id, id);
CREATE INDEX IF NOT EXISTS idx_tool_invocation_session_time ON harness_tool_invocation (session_id, started_at);
CREATE INDEX IF NOT EXISTS idx_tool_invocation_tool_time ON harness_tool_invocation (tool_name, started_at);
CREATE INDEX IF NOT EXISTS idx_tool_invocation_status_time ON harness_tool_invocation (status, started_at);
COMMENT ON TABLE harness_tool_invocation IS '工具调用日志与副作用幂等journal表';

-- ------------------------------------------------------------
-- 19. LLM Judge 人工复核表
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS eval_judge_review (
    id                VARCHAR(36)  PRIMARY KEY,
    trial_id          VARCHAR(36)  NOT NULL,
    run_id            VARCHAR(36)  NOT NULL,
    suite_id          VARCHAR(128) NOT NULL,
    case_id           VARCHAR(128) NOT NULL,
    epoch             INTEGER      NOT NULL DEFAULT 1,
    reviewer_user_id  BIGINT       NOT NULL,
    reviewer_username VARCHAR(128),
    human_pass        BOOLEAN      NOT NULL,
    human_score       NUMERIC(5,4),
    note              VARCHAR(1000),
    judge_verdict     VARCHAR(24),
    judge_pass        BOOLEAN,
    judge_source      VARCHAR(32),
    created_at        TIMESTAMP(3) NOT NULL,
    updated_at        TIMESTAMP(3) NOT NULL,
    CONSTRAINT uk_eval_judge_review_trial UNIQUE (trial_id)
);
CREATE INDEX IF NOT EXISTS idx_eval_judge_review_run ON eval_judge_review (run_id);
CREATE INDEX IF NOT EXISTS idx_eval_judge_review_suite ON eval_judge_review (suite_id);
COMMENT ON TABLE eval_judge_review IS 'LLM Judge 人工复核记录表';

-- ------------------------------------------------------------
-- 20. 会话上下文压缩摘要表（可重建视图；原始 harness_message 仍是事实源）
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS harness_session_summary (
    id                   BIGSERIAL    PRIMARY KEY,
    session_id           VARCHAR(64)  NOT NULL,
    user_id              BIGINT       NOT NULL,
    version              INTEGER      NOT NULL,
    up_to_message_id     BIGINT       NOT NULL DEFAULT 0,
    summary_text         TEXT,
    summary_json         TEXT,
    pinned_facts_json    TEXT,
    token_count          INTEGER      NOT NULL DEFAULT 0,
    source_message_count INTEGER      NOT NULL DEFAULT 0,
    model                VARCHAR(128),
    prompt_version       VARCHAR(64),
    duration_ms          BIGINT,
    created_at           TIMESTAMP(3) NOT NULL,
    CONSTRAINT uk_session_summary_session_version UNIQUE (session_id, version)
);
CREATE INDEX IF NOT EXISTS idx_session_summary_user_session
    ON harness_session_summary (user_id, session_id);
COMMENT ON TABLE harness_session_summary IS '会话上下文压缩摘要表';

-- ------------------------------------------------------------
-- 21. 历史遗留表（源 MySQL 存在但代码未使用；保留表清单一致性）
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS test_case (
    id   BIGSERIAL PRIMARY KEY,
    name VARCHAR(100)
);
