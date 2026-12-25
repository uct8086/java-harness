-- ============================================================
-- 增量迁移：Agent 评测体系 B1 自定义/回灌用例表（eval_custom_case）
--   - 新增 eval_custom_case 表：按 (suite_id, case_id) 保存脱敏后的 EvalCase JSON 快照，
--     记录来源 trial/trace/session 与创建者；SuiteRegistry 每次读取时把 enabled 行合并进
--     对应 YAML 套件，或为纯自定义 suite_id 动态合成套件。
-- 适用：已经建过库、缺少 eval_custom_case 表的数据库（含已执行 init.sql 的旧库）。
-- 执行（宿主机/外部 MySQL 手工执行一次，可重复执行）：
--   mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai < docker/mysql/init/migration_add_eval_v3.sql
-- 说明：
--   1) 本脚本仅 CREATE TABLE IF NOT EXISTS，幂等，可安全重复执行。
--   2) 新库直接执行 init.sql 即可（已包含同内容建表），无需执行本脚本。
--   3) Docker Compose bundled 模式部署时 mysql-migrate 会自动检测 eval_custom_case
--      缺失并执行本脚本（见 docker/mysql/migrate.sh）；外部/宿主机 MySQL 需手工执行一次。
-- ============================================================

CREATE TABLE IF NOT EXISTS `eval_custom_case` (
  `suite_id` VARCHAR(128) NOT NULL COMMENT '目标套件ID(默认 custom-cases 或已有 suite id)',
  `case_id` VARCHAR(128) NOT NULL COMMENT 'Case ID',
  `version` INT NOT NULL DEFAULT 1,
  `case_json` LONGTEXT NOT NULL COMMENT 'EvalCase JSON 快照',
  `enabled` TINYINT(1) NOT NULL DEFAULT 1,
  `source_trace_id` VARCHAR(64) NULL,
  `source_session_id` VARCHAR(64) NULL,
  `source_trial_id` VARCHAR(36) NULL,
  `created_by` BIGINT NULL,
  `created_at` DATETIME(3) NOT NULL,
  `updated_at` DATETIME(3) NOT NULL,
  PRIMARY KEY (`suite_id`, `case_id`),
  KEY `idx_eval_custom_case_updated` (`updated_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='评测自定义/回灌用例表';
