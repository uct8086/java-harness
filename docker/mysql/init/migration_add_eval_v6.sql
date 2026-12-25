-- ============================================================
-- 增量迁移：Agent 评测体系 P2 阶段 B（LLM Judge 人工复核表 eval_judge_review）
--   - 新增 eval_judge_review 表：评测用户对 trial 的人工判定（human_pass/human_score/note）
--     与复核时 judge 判定快照（judge_verdict/judge_pass/judge_source），用于 Judge 校准统计
--     （混淆矩阵 / agreement / Cohen's kappa / 覆盖率）。
--   - 单人复核设计：同一 trial 仅保留一条复核记录（uk_eval_judge_review_trial），
--     后写覆盖并更新 reviewer 信息与 updated_at；不保存历史版本。
-- 适用：已经建过库（含已执行 init.sql 或迁移脚本的旧库）。
-- 执行（宿主机/外部 MySQL 手工执行一次，可重复执行）：
--   mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai < docker/mysql/init/migration_add_eval_v6.sql
-- 说明：
--   1) CREATE TABLE IF NOT EXISTS 幂等，可安全重复执行；无破坏性 ALTER/DROP。
--   2) 新库直接执行 init.sql 即可（已包含同结构），无需执行本脚本。
--   3) Docker Compose bundled 模式部署时 mysql-migrate 会自动检测缺表并执行本脚本
--      （见 docker/mysql/migrate.sh）；外部/宿主机 MySQL 需手工执行一次。
--   4) 应用不会自动执行 DDL；请先备份目标库并显式确认实例/库名（避免误连 3307）。
-- ============================================================

CREATE TABLE IF NOT EXISTS `eval_judge_review` (
  `id`                VARCHAR(36)  NOT NULL COMMENT '人工复核记录ID(UUID)',
  `trial_id`          VARCHAR(36)  NOT NULL COMMENT '被复核 trial ID',
  `run_id`            VARCHAR(36)  NOT NULL COMMENT '所属运行ID(冗余便于按 run 校准统计)',
  `suite_id`          VARCHAR(128) NOT NULL COMMENT '评测套件ID(冗余便于按 suite 校准统计)',
  `case_id`           VARCHAR(128) NOT NULL COMMENT 'case ID 快照',
  `epoch`             INT          NOT NULL DEFAULT 1 COMMENT 'epoch(1..N) 快照',
  `reviewer_user_id`  BIGINT       NOT NULL COMMENT '复核人用户ID',
  `reviewer_username` VARCHAR(128) NULL COMMENT '复核人用户名快照',
  `human_pass`        TINYINT(1)   NOT NULL COMMENT '人工判定: 1通过/0不通过',
  `human_score`       DECIMAL(5,4) NULL COMMENT '人工评分(0..1, 可空)',
  `note`              VARCHAR(1000) NULL COMMENT '人工复核备注(<=1000字符)',
  `judge_verdict`     VARCHAR(24)  NULL COMMENT '复核时 judge 判定快照(PASS/FAIL/ERROR/SKIP/SCORED_PASS/SCORED_FAIL/...)',
  `judge_pass`        TINYINT(1)   NULL COMMENT '复核时 judge 通过快照(1通过/0不通过/NULL不可判定)',
  `judge_source`      VARCHAR(32)  NULL COMMENT 'judge 口径来源(llm-judge/llm-judge-aggregate/trial-verdict-fallback/trial-verdict-multi-judge/none)',
  `created_at`        DATETIME(3)  NOT NULL COMMENT '首次复核时间',
  `updated_at`        DATETIME(3)  NOT NULL COMMENT '最近复核更新时间',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_eval_judge_review_trial` (`trial_id`),
  KEY `idx_eval_judge_review_run` (`run_id`),
  KEY `idx_eval_judge_review_suite` (`suite_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='LLM Judge 人工复核记录表';
