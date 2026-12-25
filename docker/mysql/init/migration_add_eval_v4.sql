-- ============================================================
-- 增量迁移：Agent 评测体系 B2 Canary 事件与告警记录表（eval_canary_event）
--   - 新增 eval_canary_event 表：记录定时 synthetic Canary（或手动触发）的每次运行结果、
--     告警原因 JSON、Webhook 发送状态（NOT_NEEDED|SENT|FAILED|DISABLED|COOLDOWN）与错误摘要，
--     供 /api/eval/canary/status 与 /api/eval/canary/events 查询及冷却窗口判定。
-- 适用：已经建过库、缺少 eval_canary_event 表的数据库（含已执行 init.sql 的旧库）。
-- 执行（宿主机/外部 MySQL 手工执行一次，可重复执行）：
--   mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai < docker/mysql/init/migration_add_eval_v4.sql
-- 说明：
--   1) 本脚本仅 CREATE TABLE IF NOT EXISTS，幂等，可安全重复执行。
--   2) 新库直接执行 init.sql 即可（已包含同内容建表），无需执行本脚本。
--   3) Docker Compose bundled 模式部署时 mysql-migrate 会自动检测 eval_canary_event
--      缺失并执行本脚本（见 docker/mysql/migrate.sh）；外部/宿主机 MySQL 需手工执行一次。
-- ============================================================

CREATE TABLE IF NOT EXISTS `eval_canary_event` (
  `id` BIGINT NOT NULL AUTO_INCREMENT,
  `run_id` VARCHAR(36) NULL,
  `suite_id` VARCHAR(128) NOT NULL,
  `triggered_by` VARCHAR(16) NOT NULL COMMENT 'SCHEDULE|MANUAL',
  `alert_triggered` TINYINT(1) NOT NULL DEFAULT 0,
  `alert_reasons_json` LONGTEXT NULL,
  `webhook_status` VARCHAR(24) NULL COMMENT 'NOT_NEEDED|SENT|FAILED|DISABLED|COOLDOWN',
  `webhook_error` VARCHAR(500) NULL,
  `pass_at1` DOUBLE NULL,
  `gate_passed` TINYINT(1) NULL,
  `created_at` DATETIME(3) NOT NULL,
  PRIMARY KEY (`id`),
  KEY `idx_eval_canary_event_time` (`created_at`),
  KEY `idx_eval_canary_event_run` (`run_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='评测Canary事件与告警记录';
