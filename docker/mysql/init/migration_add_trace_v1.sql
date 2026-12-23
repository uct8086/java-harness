-- ============================================================
-- 增量迁移：全流程 Trace / 可观测性（v1）
--   - 新增 harness_trace_event（append-only，一次 HTTP/Agent 请求一个 trace_id）
-- 适用：已经建过库、尚无 harness_trace_event 表的数据库
-- 执行：mysql -u root -p uct8086_ai < migration_add_trace_v1.sql
-- 说明：
--   1) 本脚本只做 CREATE TABLE IF NOT EXISTS，可重复执行（幂等）；仍建议先备份。
--   2) 新库直接执行 init.sql 即可（已包含本表），无需执行本脚本。
--   3) Docker Compose 部署时 mysql-migrate 会自动检测缺表并执行本脚本
--      （见 docker/mysql/migrate.sh 的 table_exists 分支）；外部 MySQL 手工执行一次即可。
-- ============================================================

CREATE TABLE IF NOT EXISTS `harness_trace_event` (
    `id`              BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    `trace_id`        VARCHAR(64)  NOT NULL COMMENT '请求级trace_id(优先X-Trace-Id请求头, 否则UUID)',
    `span_id`         VARCHAR(64)  NOT NULL COMMENT '事件/span id(UUID或traceId-seq)',
    `parent_span_id`  VARCHAR(64)  NULL COMMENT '父span id',
    `user_id`         BIGINT       NULL COMMENT '所属用户ID',
    `session_id`      VARCHAR(64)  NULL COMMENT '会话ID',
    `stage`           VARCHAR(64)  NOT NULL COMMENT '事件阶段(如 request.start/rag_retrieve/knowledge_ingest)',
    `name`            VARCHAR(128) NULL COMMENT '事件名称',
    `status`          VARCHAR(16)  NOT NULL DEFAULT 'ok' COMMENT '状态: ok/error/degraded/skipped',
    `duration_ms`     BIGINT       NULL COMMENT '耗时(毫秒)',
    `attributes_json` LONGTEXT     NULL COMMENT '结构化属性(JSON, 超长字段按 attr-max-chars 截断)',
    `created_at`      DATETIME(3)  NOT NULL COMMENT '创建时间',
    PRIMARY KEY (`id`),
    KEY `idx_trace` (`trace_id`, `id`),
    KEY `idx_session_time` (`session_id`, `created_at`),
    KEY `idx_user_time` (`user_id`, `created_at`),
    KEY `idx_stage_time` (`stage`, `created_at`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = 'AI全流程Trace事件表';
