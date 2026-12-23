-- ============================================================
-- 增量迁移：为已有数据库添加 state_json 列（结构化会话状态，多轮改写用）
-- 适用：已经用旧版 init.sql 建过表的数据库
-- 执行：mysql -u root -p uct8086_ai < migration_add_session_state.sql
-- 说明：历史会话该列为 NULL，程序按“无状态”处理，不影响现有会话读写。
--       新版 init.sql 建表已含此列，仅需旧库执行本脚本。
-- ============================================================

-- 1. harness_session 表加 state_json 列（结构化会话状态 JSON）
ALTER TABLE `harness_session`
    ADD COLUMN `state_json` LONGTEXT NULL
    COMMENT '结构化会话状态(JSON, 多轮改写用)' AFTER `internal`;
