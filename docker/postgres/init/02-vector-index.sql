-- ============================================================
-- 派生向量索引表（PostgreSQL + pgvector）
-- ------------------------------------------------------------
-- 定位（单一 PostgreSQL 实例同时承载业务真相表 + 派生向量索引）：
--   PostgreSQL 业务真相表 = harness_knowledge_document / harness_knowledge_chunk /
--           harness_memory / harness_memory_history 等（原文、版本、状态、权限均以业务表为准）
--   PostgreSQL + pgvector派生索引 = 只存 embedding 与必要过滤/版本字段，不存原文
--
-- 表：public.harness_vector_index（应用配置 uct8086.ai.vector.table / VECTOR_TABLE 可改名）
--   source_type  : knowledge_chunk | memory
--   source_id    : 子块 UUID（knowledge_chunk）或 memory id（memory）
--   唯一约束 (source_type, source_id) 保证幂等 upsert；content_hash/embedding_model/dimensions
--   记录派生版本，内容未变且模型/维度一致时跳过重算。
--
-- 幂等：所有语句均可重复执行（CREATE EXTENSION/TABLE/INDEX IF NOT EXISTS）。
-- 说明：
--   1) 新 Docker 数据卷首次启动会由 docker-entrypoint-initdb.d 自动执行本脚本；
--   2) 已有数据卷不会自动重跑 init 脚本，可手工执行：
--        docker exec -i java-harness-postgres psql -U postgres -d postgres \
--          < docker/postgres/init/02-vector-index.sql
--      或依赖应用启动/首次写入时的自动建表（VECTOR_AUTO_CREATE_SCHEMA=true，默认开启）。
--   3) 默认维度 1024（bge-m3）。如更换 embedding 维度，请同步调整本脚本/配置
--      VECTOR_DIMENSIONS，并按 docs/rag.md / docs/memory.md 的重建步骤重建向量表；
--      pgvector 的 vector(N) 列维度不可原地变更，需要新建表/重建索引。
--   4) 兼容旧数据：不会删除/修改旧 public.vector_store 与旧 knowledge_chunk_vec（旧卷中保留）；
--      旧知识向量可调用 POST /api/knowledge/migrate-legacy 迁移，旧记忆/知识向量可调用
--      POST /api/memory/vectors/rebuild 与 POST /api/knowledge/vectors/rebuild 从业务真相表重建。
--      已有卷升级时可使用 scripts/migrate-mysql-to-postgres.py --copy-vector-from-db 把旧库
--      harness_vector_index 行原样复制到本库（保留 23 knowledge + 38 memory），不丢现有向量。
--   5) 回滚：应用侧将 VECTOR_STORE_ENABLED=false 即可禁用向量索引并降级为词面/全文检索；
--      需要彻底删除派生索引时可在确认备份后 DROP TABLE public.harness_vector_index;（不改业务表）。
-- ============================================================

CREATE EXTENSION IF NOT EXISTS vector;

CREATE TABLE IF NOT EXISTS public.harness_vector_index (
    id              BIGSERIAL PRIMARY KEY,
    source_type     VARCHAR(32)  NOT NULL,
    source_id       VARCHAR(128) NOT NULL,
    document_id     VARCHAR(128),
    memory_id       VARCHAR(128),
    user_id         BIGINT,
    visibility      VARCHAR(16),
    collection      VARCHAR(128),
    status          VARCHAR(16)  NOT NULL DEFAULT 'active',
    scope_type      VARCHAR(16),
    scope_id        VARCHAR(128),
    category        VARCHAR(64),
    kind            VARCHAR(16),
    embedding_model VARCHAR(128) NOT NULL,
    dimensions      INTEGER      NOT NULL,
    content_hash    VARCHAR(64),
    version         INTEGER,
    metadata        JSONB        NOT NULL DEFAULT '{}'::jsonb,
    embedding       vector(1024) NOT NULL,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT uq_harness_vector_index_source UNIQUE (source_type, source_id)
);

-- 过滤索引：按 source_type / 模型 / 维度 / 状态 / 用户 / collection / document 过滤
CREATE INDEX IF NOT EXISTS idx_harness_vector_index_filter
    ON public.harness_vector_index
    (source_type, embedding_model, dimensions, status, user_id, collection, document_id);

-- 向量索引：HNSW + cosine 距离（维度 <= 2000 时可用；> 2000 请改用 IVFFlat 或降维）
CREATE INDEX IF NOT EXISTS idx_harness_vector_index_embedding_hnsw
    ON public.harness_vector_index USING hnsw (embedding vector_cosine_ops);

COMMENT ON TABLE public.harness_vector_index IS
    '派生向量索引（PostgreSQL 业务表为真相源；仅存 embedding 与过滤/版本字段，不存原文）';
COMMENT ON COLUMN public.harness_vector_index.source_type IS 'knowledge_chunk | memory';
COMMENT ON COLUMN public.harness_vector_index.source_id IS '子块 UUID 或 memory id';
COMMENT ON COLUMN public.harness_vector_index.content_hash IS '派生内容 SHA-256（幂等跳过未变内容）';
COMMENT ON COLUMN public.harness_vector_index.embedding_model IS '生成向量的模型名';
COMMENT ON COLUMN public.harness_vector_index.dimensions IS '向量维度（须与 embedding 模型一致）';
