-- ============================================================
-- 增量迁移：工具调用日志 / 副作用幂等 journal（P0 batch 2B）
--   - 新增 harness_tool_invocation（每次逻辑工具调用一行：审计 + 副作用幂等）
--   - 唯一约束 (user_id, idempotency_key)：写/副作用工具执行前抢占 RUNNING，
--     SUCCEEDED 复用缓存结果，RUNNING 拒绝并发重复执行，FAILED/CANCELLED 不自动重试
-- 适用：已经建过库、尚无 harness_tool_invocation 表的数据库
-- 执行：mysql -u root -p uct8086_ai < migration_add_tool_invocation_v1.sql
-- 说明：
--   1) 本脚本只做 CREATE TABLE IF NOT EXISTS，可重复执行（幂等）；仍建议先备份。
--   2) 新库直接执行 init.sql 即可（已包含本表），无需执行本脚本。
--   3) Docker Compose bundled 模式部署时 mysql-migrate 会自动检测缺表并执行本脚本
--      （见 docker/mysql/migrate.sh 的 table_exists 分支）；外部/宿主机 MySQL 需手工执行一次。
--   4) 表缺失或 DB 异常时后端仅记 warn（best-effort），不会阻塞工具执行。
-- ============================================================

CREATE TABLE IF NOT EXISTS `harness_tool_invocation` (
    `id`              BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    `request_id`      VARCHAR(128) NULL COMMENT '请求/trace标识(优先traceId, 否则runId)',
    `run_id`          VARCHAR(64)  NULL COMMENT '单次运行ID(runId)',
    `session_id`      VARCHAR(64)  NULL COMMENT '会话ID',
    `user_id`         BIGINT       NOT NULL DEFAULT 0 COMMENT '所属用户ID(0=未知)',
    `tool_call_id`    VARCHAR(128) NULL COMMENT '服务端生成的工具调用标识',
    `tool_name`       VARCHAR(128) NOT NULL COMMENT '工具名',
    `category`        VARCHAR(32)  NULL COMMENT '工具类别(如 FILE_IO/SHELL/MCP)',
    `status`          VARCHAR(16)  NOT NULL COMMENT '状态: RUNNING/SUCCEEDED/FAILED/DENIED/REJECTED/CANCELLED',
    `error_type`      VARCHAR(32)  NULL COMMENT '错误类型: TRANSIENT/VALIDATION/PERMISSION_DENIED/NOT_FOUND/BUSINESS/INTERNAL/UNKNOWN',
    `idempotency_key` VARCHAR(128) NOT NULL COMMENT '确定性幂等键(写工具 idem:hash; 审计/拒绝 audit:hash)',
    `arguments_hash`  VARCHAR(64)  NOT NULL COMMENT '参数canonical JSON的SHA-256',
    `arguments_json`  LONGTEXT     NULL COMMENT '脱敏截断后的参数JSON',
    `result_text`     LONGTEXT     NULL COMMENT '脱敏截断后的结果/错误文本',
    `attempts`        INT          NOT NULL DEFAULT 0 COMMENT '物理尝试次数(含首次)',
    `started_at`      DATETIME(3)  NOT NULL COMMENT '开始时间',
    `finished_at`     DATETIME(3)  NULL COMMENT '结束时间',
    `duration_ms`     BIGINT       NULL COMMENT '耗时(毫秒)',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_tool_invocation_idem` (`user_id`, `idempotency_key`),
    KEY `idx_tool_invocation_run` (`run_id`, `id`),
    KEY `idx_tool_invocation_session_time` (`session_id`, `started_at`),
    KEY `idx_tool_invocation_tool_time` (`tool_name`, `started_at`),
    KEY `idx_tool_invocation_status_time` (`status`, `started_at`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '工具调用日志与副作用幂等journal表';
