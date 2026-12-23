-- ============================================================
-- 增量迁移：Memory 体系 v1
--   - harness_memory 增加 scope/kind/status/source/importance/verified/confidence/
--     supersedes_id/content_hash/access_count/last_accessed_at/valid_from/valid_to/deleted_at
--     及索引（idx_user_status / idx_hash / idx_user_kind）
--   - 新增 harness_memory_history（append-only 变更历史）
-- 适用：已经用旧版 init.sql 建过 harness_memory 表的数据库
-- 执行：mysql -u root -p uct8086_ai < migration_add_memory_v2.sql
-- 说明：
--   1) 本脚本会修改表结构，请先备份数据库；ALTER TABLE 不是幂等的，只需执行一次。
--   2) 旧数据保留：新列均有默认值/NULL，历史记忆默认 scope_type='user'、
--      status='active'、kind='fact'、source_type='user_stated'、importance=3。
--   3) 新库直接执行 init.sql 即可（已包含 v1 列与历史表），无需执行本脚本。
--   4) 若并行任务已把 harness_session.state_json 合并到 init.sql，并不影响本脚本。
-- ============================================================

-- 1. harness_memory 扩展 v1 列
ALTER TABLE `harness_memory`
    ADD COLUMN `scope_type`  VARCHAR(16)  NOT NULL DEFAULT 'user'
        COMMENT '作用域类型(user, 预留session等)' AFTER `updated_at`,
    ADD COLUMN `scope_id`    VARCHAR(128) NOT NULL DEFAULT ''
        COMMENT '作用域ID(v1写userId字符串)' AFTER `scope_type`,
    ADD COLUMN `kind`        VARCHAR(16)  NOT NULL DEFAULT 'fact'
        COMMENT '记忆类型: fact/preference/rule/summary' AFTER `scope_id`,
    ADD COLUMN `status`      VARCHAR(16)  NOT NULL DEFAULT 'active'
        COMMENT '状态: active/superseded/forgotten' AFTER `kind`,
    ADD COLUMN `source_type` VARCHAR(24)  NOT NULL DEFAULT 'user_stated'
        COMMENT '来源: user_stated/agent_inferred/consolidator/tool_verified/imported' AFTER `status`,
    ADD COLUMN `source_ref`  VARCHAR(255) NULL
        COMMENT '来源引用(sessionId/messageId/turn)' AFTER `source_type`,
    ADD COLUMN `importance`  TINYINT      NOT NULL DEFAULT 3
        COMMENT '重要性(1-5)' AFTER `source_ref`,
    ADD COLUMN `verified`    TINYINT(1)   NOT NULL DEFAULT 0
        COMMENT '是否已确认' AFTER `importance`,
    ADD COLUMN `confidence`  DECIMAL(4,3) NULL
        COMMENT '置信度(0-1)' AFTER `verified`,
    ADD COLUMN `supersedes_id` VARCHAR(64) NULL
        COMMENT '被替代的旧记忆ID' AFTER `confidence`,
    ADD COLUMN `content_hash` CHAR(64)    NULL
        COMMENT '规范化文本SHA-256(去重)' AFTER `supersedes_id`,
    ADD COLUMN `access_count` INT         NOT NULL DEFAULT 0
        COMMENT '被检索命中次数' AFTER `content_hash`,
    ADD COLUMN `last_accessed_at` DATETIME(3) NULL
        COMMENT '最后被检索命中时间' AFTER `access_count`,
    ADD COLUMN `valid_from`  DATETIME(3)  NULL
        COMMENT '有效期开始' AFTER `last_accessed_at`,
    ADD COLUMN `valid_to`    DATETIME(3)  NULL
        COMMENT '有效期结束' AFTER `valid_from`,
    ADD COLUMN `deleted_at`  DATETIME(3)  NULL
        COMMENT '软删除时间(forget)' AFTER `valid_to`,
    ADD KEY `idx_user_status` (`user_id`, `status`),
    ADD KEY `idx_hash` (`user_id`, `content_hash`),
    ADD KEY `idx_user_kind` (`user_id`, `kind`);

-- 2. append-only 变更历史表
CREATE TABLE IF NOT EXISTS `harness_memory_history` (
    `id`          BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    `memory_id`   VARCHAR(64)  NULL COMMENT '关联记忆ID(可为NULL)',
    `user_id`     BIGINT       NOT NULL COMMENT '所属用户ID',
    `action`      VARCHAR(16)  NOT NULL COMMENT 'add/update/supersede/forget/restore/merge/promote/demote',
    `before_json` LONGTEXT     NULL COMMENT '变动前快照(JSON)',
    `after_json`  LONGTEXT     NULL COMMENT '变动后快照(JSON)',
    `actor`       VARCHAR(32)  NOT NULL COMMENT '操作者: user/agent/consolidator/maintenance/admin',
    `session_id`  VARCHAR(64)  NULL COMMENT '来源会话ID',
    `reason`      VARCHAR(255) NULL COMMENT '变更原因',
    `undoable`    TINYINT(1)   NOT NULL DEFAULT 1 COMMENT '是否可撤销',
    `created_at`  DATETIME(3)  NULL COMMENT '创建时间',
    PRIMARY KEY (`id`),
    KEY `idx_user_memory` (`user_id`, `memory_id`),
    KEY `idx_user_created_at` (`user_id`, `created_at`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = 'AI记忆变更历史表';
