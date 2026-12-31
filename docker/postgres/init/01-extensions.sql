-- =========================================
-- PostgreSQL 16 + pgvector / pg_trgm 扩展初始化
-- 容器首次启动时自动执行（已有数据卷可重复执行本目录脚本或 docker/postgres/migrate.sh）
-- 业务真相表见 03-business-schema.sql，派生向量索引表见 02-vector-index.sql
-- =========================================

CREATE EXTENSION IF NOT EXISTS vector;
CREATE EXTENSION IF NOT EXISTS hstore;
CREATE EXTENSION IF NOT EXISTS "uuid-ossp";
-- 中文/英文关键词模糊检索（替代 MySQL FULLTEXT ngram）：gin_trgm_ops 表达式索引 + word_similarity
CREATE EXTENSION IF NOT EXISTS pg_trgm;
