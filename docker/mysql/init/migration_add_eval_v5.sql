-- ============================================================
-- 增量迁移：Agent 评测体系 P2 阶段 A（A/B 实验元数据列）
--   - eval_run 新增可空列：experiment_id / experiment_name / variant_name
--   - 新增索引 idx_eval_run_experiment(experiment_id)
-- 适用：已经建过库（含已执行 init.sql 或 migration_add_eval_v1.sql 的旧库）。
-- 执行（宿主机/外部 MySQL 手工执行一次，可重复执行）：
--   mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai < docker/mysql/init/migration_add_eval_v5.sql
-- 说明：
--   1) MySQL 8 不支持 ALTER TABLE ... ADD COLUMN 的 IF NOT EXISTS 语法，本脚本通过
--      information_schema + PREPARE/EXECUTE 动态 SQL 逐列/逐索引检测，幂等，可安全重复执行。
--   2) 新库直接执行 init.sql 即可（已包含同结构），无需执行本脚本。
--   3) Docker Compose bundled 模式部署时 mysql-migrate 会自动检测缺列/缺索引并执行本脚本
--      （见 docker/mysql/migrate.sh）；外部/宿主机 MySQL 需手工执行一次。
-- ============================================================

SET @db_name := DATABASE();

SET @col_exists := (
    SELECT COUNT(*) FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = @db_name AND TABLE_NAME = 'eval_run' AND COLUMN_NAME = 'experiment_id'
);
SET @sql := IF(@col_exists = 0,
    'ALTER TABLE `eval_run` ADD COLUMN `experiment_id` VARCHAR(36) NULL COMMENT ''A/B 实验ID(UUID)''',
    'SELECT 1');
PREPARE stmt FROM @sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @col_exists := (
    SELECT COUNT(*) FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = @db_name AND TABLE_NAME = 'eval_run' AND COLUMN_NAME = 'experiment_name'
);
SET @sql := IF(@col_exists = 0,
    'ALTER TABLE `eval_run` ADD COLUMN `experiment_name` VARCHAR(200) NULL COMMENT ''A/B 实验名称''',
    'SELECT 1');
PREPARE stmt FROM @sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @col_exists := (
    SELECT COUNT(*) FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = @db_name AND TABLE_NAME = 'eval_run' AND COLUMN_NAME = 'variant_name'
);
SET @sql := IF(@col_exists = 0,
    'ALTER TABLE `eval_run` ADD COLUMN `variant_name` VARCHAR(64) NULL COMMENT ''A/B variant 名称''',
    'SELECT 1');
PREPARE stmt FROM @sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @idx_exists := (
    SELECT COUNT(*) FROM information_schema.STATISTICS
    WHERE TABLE_SCHEMA = @db_name AND TABLE_NAME = 'eval_run'
      AND INDEX_NAME = 'idx_eval_run_experiment'
);
SET @sql := IF(@idx_exists = 0,
    'ALTER TABLE `eval_run` ADD KEY `idx_eval_run_experiment` (`experiment_id`)',
    'SELECT 1');
PREPARE stmt FROM @sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
