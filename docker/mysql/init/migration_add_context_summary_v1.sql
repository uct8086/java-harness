-- ============================================================
-- 增量迁移：会话上下文压缩摘要表 harness_session_summary（v1）
--   - 原始消息仍是事实源（harness_message 不修改/不删除）；
--   - 摘要仅作为可重建的视图，按 session_id + version 递增保存，
--     保留旧版本用于回放/重建，active = version 最大；
--   - up_to_message_id 为 checkpoint（摘要覆盖到的最后一条原始消息 id）。
-- 适用：已经建过库、尚无 harness_session_summary 表的数据。
-- 执行：mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai < migration_add_context_summary_v1.sql
-- 说明：
--   1) 本脚本只做 CREATE TABLE IF NOT EXISTS，可重复执行（幂等）；仍建议先备份。
--   2) 新库直接执行 init.sql 即可（已包含本表），无需执行本脚本。
--   3) Docker Compose 部署时 mysql-migrate 会自动检测缺表并执行本脚本
--      （见 docker/mysql/migrate.sh 的 table_exists 分支）；外部 MySQL 手工执行一次即可。
-- ============================================================

CREATE TABLE IF NOT EXISTS `harness_session_summary` (
    `id`                  BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    `session_id`          VARCHAR(64)  NOT NULL COMMENT '会话ID',
    `user_id`             BIGINT       NOT NULL COMMENT '所属用户ID(按用户隔离)',
    `version`             INT          NOT NULL COMMENT '同会话摘要版本(从1递增; 最新active=最大version)',
    `up_to_message_id`    BIGINT       NOT NULL DEFAULT 0 COMMENT 'checkpoint: 摘要覆盖到的最后一条原始消息ID',
    `summary_text`        LONGTEXT     NULL COMMENT '渲染后的摘要文本(注入Prompt用, 含Pinned critical facts)',
    `summary_json`        LONGTEXT     NULL COMMENT '结构化摘要JSON(goal/confirmedFacts/constraints/permissions/entities/decisions/toolResults/openQuestions/pinnedFacts)',
    `pinned_facts_json`   LONGTEXT     NULL COMMENT '关键事实数组JSON(pinnedFacts)',
    `token_count`         INT          NOT NULL DEFAULT 0 COMMENT '摘要文本估算token数',
    `source_message_count` INT         NOT NULL DEFAULT 0 COMMENT '本摘要累计覆盖的原始消息数',
    `model`               VARCHAR(128) NULL COMMENT '摘要LLM模型',
    `prompt_version`      VARCHAR(64)  NULL COMMENT '摘要Prompt版本(便于A/B与回放)',
    `duration_ms`         BIGINT       NULL COMMENT '压缩耗时(毫秒)',
    `created_at`          DATETIME(3)  NOT NULL COMMENT '创建时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_session_summary_session_version` (`session_id`, `version`),
    KEY `idx_session_summary_user_session` (`user_id`, `session_id`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '会话上下文压缩摘要表';
