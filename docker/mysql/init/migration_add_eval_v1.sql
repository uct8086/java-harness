-- ============================================================
-- 增量迁移：Agent 评测体系 V1（评测运行 + trial 证据/评分）
--   - 新增 eval_run（运行清单/指标/切片/门禁/基线）
--   - 新增 eval_trial（不可变 evidence 快照 + grader 结果，唯一键 run_id+case_id+epoch）
-- 适用：已经建过库、尚无 eval_run / eval_trial 表的数据库
-- 执行：mysql -u root -p uct8086_ai < migration_add_eval_v1.sql
-- 说明：
--   1) 本脚本只做 CREATE TABLE IF NOT EXISTS，可重复执行（幂等）；仍建议先备份。
--   2) 新库直接执行 init.sql 即可（已包含两张表），无需执行本脚本。
--   3) Docker Compose bundled 模式部署时 mysql-migrate 会自动检测缺表并执行本脚本
--      （见 docker/mysql/migrate.sh 的 table_exists 分支）；外部/宿主机 MySQL 需手工执行一次。
-- ============================================================

CREATE TABLE IF NOT EXISTS `eval_run` (
    `id`              VARCHAR(36)  NOT NULL COMMENT '运行ID(UUID)',
    `suite_id`        VARCHAR(128) NOT NULL COMMENT '评测套件ID',
    `suite_version`   INT          NOT NULL DEFAULT 1 COMMENT '套件版本',
    `suite_hash`      VARCHAR(64)  NULL COMMENT '套件内容哈希(SHA-256)',
    `name`            VARCHAR(200) NULL COMMENT '运行名称',
    `note`            VARCHAR(1000) NULL COMMENT '运行备注',
    `status`          VARCHAR(16)  NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING/RUNNING/COMPLETED/FAILED/CANCELLED',
    `epochs`          INT          NOT NULL DEFAULT 1 COMMENT '每个 case 重复 trial 次数',
    `planned_trials`  INT          NOT NULL DEFAULT 0 COMMENT '计划 trial 总数',
    `pass_count`      INT          NOT NULL DEFAULT 0 COMMENT 'SCORED_PASS 数',
    `fail_count`      INT          NOT NULL DEFAULT 0 COMMENT 'SCORED_FAIL 数',
    `error_count`     INT          NOT NULL DEFAULT 0 COMMENT 'ERROR 数',
    `limit_count`     INT          NOT NULL DEFAULT 0 COMMENT 'LIMIT 数',
    `unscored_count`  INT          NOT NULL DEFAULT 0 COMMENT 'UNSCORED 数',
    `cancelled_count` INT          NOT NULL DEFAULT 0 COMMENT 'CANCELLED 数',
    `excluded_count`  INT          NOT NULL DEFAULT 0 COMMENT 'EXCLUDED 数',
    `zeroed_count`    INT          NOT NULL DEFAULT 0 COMMENT 'ZEROED 数',
    `metrics_json`    LONGTEXT     NULL COMMENT '聚合指标 JSON(RunMetrics)',
    `slices_json`     LONGTEXT     NULL COMMENT '切片指标 JSON(SliceMetrics[])',
    `gate_json`       LONGTEXT     NULL COMMENT '门禁结果 JSON(GateResult)',
    `manifest_json`   LONGTEXT     NULL COMMENT '运行清单 JSON(RunManifest，不含密钥)',
    `baseline_run_id` VARCHAR(36)  NULL COMMENT '显式指定的基线运行ID',
    `created_by`      BIGINT       NULL COMMENT '发起用户ID',
    `error_message`   TEXT         NULL COMMENT '运行失败/取消原因',
    `started_at`      DATETIME(3)  NULL COMMENT '开始时间',
    `finished_at`     DATETIME(3)  NULL COMMENT '结束时间',
    `created_at`      DATETIME(3)  NOT NULL COMMENT '创建时间',
    PRIMARY KEY (`id`),
    KEY `idx_eval_run_suite_created` (`suite_id`, `created_at`),
    KEY `idx_eval_run_status_created` (`status`, `created_at`),
    KEY `idx_eval_run_created` (`created_at`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = 'Agent评测运行表';

CREATE TABLE IF NOT EXISTS `eval_trial` (
    `id`            VARCHAR(36)  NOT NULL COMMENT 'trial ID(UUID)',
    `run_id`        VARCHAR(36)  NOT NULL COMMENT '所属运行ID',
    `case_id`       VARCHAR(128) NOT NULL COMMENT 'case ID',
    `case_version`  INT          NOT NULL DEFAULT 1 COMMENT 'case 版本快照',
    `epoch`         INT          NOT NULL DEFAULT 1 COMMENT 'epoch(1..N)',
    `verdict`       VARCHAR(24)  NOT NULL COMMENT 'SCORED_PASS/SCORED_FAIL/UNSCORED/ERROR/LIMIT/CANCELLED/EXCLUDED/ZEROED',
    `trace_id`      VARCHAR(64)  NULL COMMENT '首个 trace id',
    `session_id`    VARCHAR(64)  NULL COMMENT 'trial 独立会话ID',
    `resolved_query` TEXT        NULL COMMENT '最终 resolved query',
    `final_output`  LONGTEXT     NULL COMMENT '最终输出(Final Output 证据)',
    `evidence_json` LONGTEXT     NULL COMMENT '不可变 TrialEvidence JSON(离线重评输入)',
    `scores_json`   LONGTEXT     NULL COMMENT 'GraderResult[] JSON',
    `duration_ms`   BIGINT       NULL COMMENT '耗时(毫秒)',
    `input_tokens`  BIGINT       NULL COMMENT '输入 token',
    `output_tokens` BIGINT       NULL COMMENT '输出 token',
    `cost`          DOUBLE       NULL COMMENT '成本',
    `error_message` TEXT         NULL COMMENT '错误/UNSCORED/取消原因',
    `retry_count`   INT          NOT NULL DEFAULT 0 COMMENT '重试次数',
    `started_at`    DATETIME(3)  NULL COMMENT '开始时间',
    `finished_at`   DATETIME(3)  NULL COMMENT '结束时间',
    `created_at`    DATETIME(3)  NOT NULL COMMENT '创建时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_eval_trial_run_case_epoch` (`run_id`, `case_id`, `epoch`),
    KEY `idx_eval_trial_run` (`run_id`),
    KEY `idx_eval_trial_verdict` (`verdict`),
    KEY `idx_eval_trial_case` (`case_id`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = 'Agent评测Trial记录表';
