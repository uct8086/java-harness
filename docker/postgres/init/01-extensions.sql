-- =========================================
-- PostgreSQL + pgvector 扩展初始化
-- 容器首次启动时自动执行
-- 派生向量索引表见 02-vector-index.sql（默认 public.harness_vector_index）
-- =========================================

CREATE EXTENSION IF NOT EXISTS vector;
CREATE EXTENSION IF NOT EXISTS hstore;
CREATE EXTENSION IF NOT EXISTS "uuid-ossp";
