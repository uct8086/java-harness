-- ============================================================
-- UCT8086-AI 数据库初始化脚本（MySQL 8.0+）
-- ============================================================
-- 用法：
--   1. 创建数据库（如尚未创建）：
--        CREATE DATABASE IF NOT EXISTS `uct8086_ai` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
--   2. 执行本脚本：
--        mysql -u root -p uct8086_ai < init.sql
--   （或直接在 Navicat / DataGrip 中打开执行）
-- 说明：本脚本幂等（IF NOT EXISTS），可重复执行。
-- ============================================================

-- ------------------------------------------------------------
-- 1. 会话表
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `harness_session` (
    `id`            VARCHAR(64)  NOT NULL COMMENT '会话ID(UUID)',
    `user_id`       BIGINT       NOT NULL COMMENT '所属用户ID',
    `name`          VARCHAR(200) NULL COMMENT '会话名称',
    `created_at`    DATETIME(3)  NULL COMMENT '创建时间',
    `updated_at`    DATETIME(3)  NULL COMMENT '更新时间',
    `message_count` INT          NOT NULL DEFAULT 0 COMMENT '消息数量',
    `internal`      TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '内部会话(子代理派生,会话列表不显示)',
    `state_json`    LONGTEXT     NULL COMMENT '结构化会话状态(JSON, 多轮改写用)',
    PRIMARY KEY (`id`),
    KEY `idx_user_id` (`user_id`),
    KEY `idx_updated_at` (`updated_at`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = 'AI会话表';

-- 已有库升级：执行 migration_add_internal.sql（添加 internal 列）
-- 已有库升级：执行 migration_add_session_state.sql（添加 state_json 列）

-- ------------------------------------------------------------
-- 2. 会话消息表
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `harness_message` (
    `id`              BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    `user_id`         BIGINT       NOT NULL COMMENT '所属用户ID',
    `session_id`      VARCHAR(64)  NOT NULL COMMENT '会话ID',
    `role`            VARCHAR(20)  NOT NULL COMMENT '消息角色: SYSTEM/USER/ASSISTANT/TOOL',
    `content`         LONGTEXT     NULL COMMENT '消息内容',
    `tool_calls_json` LONGTEXT     NULL COMMENT '工具调用列表(JSON)',
    `tool_call_id`    VARCHAR(128) NULL COMMENT '工具调用ID',
    `created_at`      DATETIME(3)  NULL COMMENT '创建时间',
    PRIMARY KEY (`id`),
    KEY `idx_user_id` (`user_id`),
    KEY `idx_session_id` (`session_id`),
    KEY `idx_created_at` (`created_at`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = 'AI会话消息表';

-- ------------------------------------------------------------
-- 3. 用户表
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `auth_user` (
    `id`            BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    `username`      VARCHAR(64)  NOT NULL COMMENT '用户名(唯一)',
    `password_hash` VARCHAR(128) NOT NULL COMMENT '密码哈希(BCrypt)',
    `display_name`  VARCHAR(128) NULL COMMENT '显示名',
    `enabled`       TINYINT(1)   NOT NULL DEFAULT 1 COMMENT '是否启用',
    `created_at`    DATETIME(3)  NULL COMMENT '创建时间',
    `updated_at`    DATETIME(3)  NULL COMMENT '更新时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_username` (`username`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '用户表';

-- ------------------------------------------------------------
-- 4. 角色表
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `auth_role` (
    `id`          BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    `name`        VARCHAR(64)  NOT NULL COMMENT '角色名(如 ROLE_ADMIN)',
    `description` VARCHAR(255) NULL COMMENT '角色描述',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_role_name` (`name`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '角色表';

-- ------------------------------------------------------------
-- 5. 用户-角色关联表
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `auth_user_role` (
    `user_id` BIGINT NOT NULL COMMENT '用户ID',
    `role_id` BIGINT NOT NULL COMMENT '角色ID',
    PRIMARY KEY (`user_id`, `role_id`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '用户-角色关联表';

-- ------------------------------------------------------------
-- 6. 初始化默认角色
-- ------------------------------------------------------------
INSERT INTO `auth_role` (`name`, `description`) VALUES
    ('ROLE_USER', '普通用户'),
    ('ROLE_ADMIN', '管理员'),
    ('ROLE_EVAL', '评测专用用户')
ON DUPLICATE KEY UPDATE `description` = VALUES(`description`);

-- ------------------------------------------------------------
-- 7. 初始化默认管理员账号：admin / admin123
--    密码为 BCrypt 哈希。首次部署后请尽快修改密码！
-- ------------------------------------------------------------
INSERT INTO `auth_user` (`username`, `password_hash`, `display_name`, `enabled`, `created_at`, `updated_at`)
VALUES ('admin', '$2a$10$z4Wu9NFQg7C5a8KwL6hZeehUcsK0U.OvseVTOJBic162lTe3uI0Nm', '系统管理员', 1, NOW(3), NOW(3))
ON DUPLICATE KEY UPDATE `username` = `username`;

-- ------------------------------------------------------------
-- 8. 关联 admin 用户到 ADMIN 角色
-- ------------------------------------------------------------
INSERT INTO `auth_user_role` (`user_id`, `role_id`)
SELECT u.id, r.id FROM `auth_user` u, `auth_role` r
WHERE u.username = 'admin' AND r.name = 'ROLE_ADMIN'
ON DUPLICATE KEY UPDATE `user_id` = `user_id`;

-- ------------------------------------------------------------
-- 9. 初始化测试用户：Cruise / 321432（普通用户）
-- ------------------------------------------------------------
INSERT INTO `auth_user` (`username`, `password_hash`, `display_name`, `enabled`, `created_at`, `updated_at`)
VALUES ('Cruise', '$2a$10$dcPsx28TUC1XoVXlycFT5.Pg9OhB2.0Adf7VNAHl9aFVhthsQvAgy', 'Cruise', 1, NOW(3), NOW(3))
ON DUPLICATE KEY UPDATE `username` = `username`;

-- ------------------------------------------------------------
-- 10. 关联 Cruise 用户到 USER 角色
-- ------------------------------------------------------------
INSERT INTO `auth_user_role` (`user_id`, `role_id`)
SELECT u.id, r.id FROM `auth_user` u, `auth_role` r
WHERE u.username = 'Cruise' AND r.name = 'ROLE_USER'
ON DUPLICATE KEY UPDATE `user_id` = `user_id`;

-- ------------------------------------------------------------
-- 10.1 初始化评测专用账号：mofete / mofete123（ROLE_EVAL）
--      仅允许名单内的评测专用用户访问 /api/eval/**；密码为 BCrypt 哈希。
--      幂等：已存在时不覆盖现有密码与资料；ROLE_EVAL 关联缺失时补齐。
-- ------------------------------------------------------------
INSERT INTO `auth_user` (`username`, `password_hash`, `display_name`, `enabled`, `created_at`, `updated_at`)
VALUES ('mofete', '$2a$10$n8uaOPrlq75HZvT0EpKY6eC8fAhJVR3E1Qy/PLS7Vph3xnDA5Ex52', '评测专用账号', 1, NOW(3), NOW(3))
ON DUPLICATE KEY UPDATE `username` = `username`;

INSERT INTO `auth_user_role` (`user_id`, `role_id`)
SELECT u.id, r.id FROM `auth_user` u, `auth_role` r
WHERE u.username = 'mofete' AND r.name = 'ROLE_EVAL'
ON DUPLICATE KEY UPDATE `user_id` = `user_id`;

-- ------------------------------------------------------------
-- 11. 记忆表（替代文件式 FileMemoryStore，按用户隔离；v1 扩展字段）
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `harness_memory` (
    `id`          VARCHAR(64)  NOT NULL COMMENT '记忆ID(UUID)',
    `user_id`     BIGINT       NOT NULL COMMENT '所属用户ID',
    `category`    VARCHAR(64)  NOT NULL COMMENT '分类',
    `content`     LONGTEXT     NULL COMMENT '记忆内容',
    `created_at`  DATETIME(3)  NULL COMMENT '创建时间',
    `updated_at`  DATETIME(3)  NULL COMMENT '更新时间',
    `scope_type`  VARCHAR(16)  NOT NULL DEFAULT 'user' COMMENT '作用域类型(user, 预留session等)',
    `scope_id`    VARCHAR(128) NOT NULL DEFAULT '' COMMENT '作用域ID(v1写userId字符串)',
    `kind`        VARCHAR(16)  NOT NULL DEFAULT 'fact' COMMENT '记忆类型: fact/preference/rule/summary',
    `status`      VARCHAR(16)  NOT NULL DEFAULT 'active' COMMENT '状态: active/superseded/forgotten',
    `source_type` VARCHAR(24)  NOT NULL DEFAULT 'user_stated' COMMENT '来源: user_stated/agent_inferred/consolidator/tool_verified/imported',
    `source_ref`  VARCHAR(255) NULL COMMENT '来源引用(sessionId/messageId/turn)',
    `importance`  TINYINT      NOT NULL DEFAULT 3 COMMENT '重要性(1-5)',
    `verified`    TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '是否已确认',
    `confidence`  DECIMAL(4,3) NULL COMMENT '置信度(0-1)',
    `supersedes_id` VARCHAR(64) NULL COMMENT '被替代的旧记忆ID',
    `content_hash` CHAR(64)    NULL COMMENT '规范化文本SHA-256(去重)',
    `access_count` INT         NOT NULL DEFAULT 0 COMMENT '被检索命中次数',
    `last_accessed_at` DATETIME(3) NULL COMMENT '最后被检索命中时间',
    `valid_from`  DATETIME(3)  NULL COMMENT '有效期开始',
    `valid_to`    DATETIME(3)  NULL COMMENT '有效期结束',
    `deleted_at`  DATETIME(3)  NULL COMMENT '软删除时间(forget)',
    PRIMARY KEY (`id`),
    KEY `idx_user_id` (`user_id`),
    KEY `idx_user_category` (`user_id`, `category`),
    KEY `idx_user_status` (`user_id`, `status`),
    KEY `idx_hash` (`user_id`, `content_hash`),
    KEY `idx_user_kind` (`user_id`, `kind`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = 'AI记忆表';

-- ------------------------------------------------------------
-- 11.1 记忆变更历史表（append-only；add/update/supersede/forget/restore/merge）
-- ------------------------------------------------------------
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

-- 已有库升级：执行 migration_add_memory_v2.sql（为旧库补 v1 记忆列与 harness_memory_history 表）

-- ------------------------------------------------------------
-- 12. 成本使用明细表（替代内存 CostTracker 累计，按用户隔离）
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `cost_usage` (
    `id`             BIGINT      NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    `user_id`        BIGINT      NOT NULL COMMENT '所属用户ID',
    `session_id`     VARCHAR(64) NOT NULL COMMENT '会话ID',
    `input_tokens`   BIGINT      NOT NULL DEFAULT 0 COMMENT '输入token数',
    `output_tokens`  BIGINT      NOT NULL DEFAULT 0 COMMENT '输出token数',
    `total_tokens`   BIGINT      NOT NULL DEFAULT 0 COMMENT '总token数',
    `cost`           DECIMAL(20,6) NOT NULL DEFAULT 0 COMMENT '成本(CNY)',
    `created_at`     DATETIME(3) NULL COMMENT '创建时间',
    PRIMARY KEY (`id`),
    KEY `idx_user_id` (`user_id`),
    KEY `idx_user_session` (`user_id`, `session_id`),
    KEY `idx_created_at` (`created_at`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = 'AI成本使用明细表';

-- ------------------------------------------------------------
-- 13. 用户技能表（替代文件式用户技能，按用户隔离；系统技能仍走代码目录）
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `harness_skill` (
    `id`            BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    `user_id`       BIGINT       NOT NULL COMMENT '所属用户ID',
    `name`          VARCHAR(128) NOT NULL COMMENT '技能名',
    `description`   VARCHAR(512) NULL COMMENT '技能描述',
    `content`       LONGTEXT     NULL COMMENT '技能内容(Markdown)',
    `metadata_json` TEXT         NULL COMMENT '元数据(JSON)',
    `when_to_use`     LONGTEXT     NULL COMMENT '触发场景(何时使用)',
    `when_not_to_use` LONGTEXT     NULL COMMENT '负样本(何时不要使用)',
    `category`        VARCHAR(128) NULL COMMENT '技能大类(Skill Tree)',
    `subcategory`     VARCHAR(128) NULL COMMENT '技能子类(Skill Tree)',
    `created_at`    DATETIME(3)  NULL COMMENT '创建时间',
    `updated_at`    DATETIME(3)  NULL COMMENT '更新时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_user_skill` (`user_id`, `name`),
    KEY `idx_user_id` (`user_id`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = 'AI用户技能表';

-- 已有库升级：执行 migration_add_skills_v2.sql（为 harness_skill 补 when_to_use/when_not_to_use/category/subcategory 列）

-- ------------------------------------------------------------
-- 14. 知识库文档表（RAG v2 真相源：文档级元数据/权限/状态）
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `harness_knowledge_document` (
    `id`            VARCHAR(64)  NOT NULL COMMENT '文档ID(UUID)',
    `owner_user_id` BIGINT       NULL COMMENT '所属用户ID(NULL=历史共享文档)',
    `visibility`    VARCHAR(16)  NOT NULL DEFAULT 'shared' COMMENT '可见性: shared/private',
    `collection`    VARCHAR(128) NULL COMMENT '知识集合/分类',
    `title`         VARCHAR(255) NULL COMMENT '文档标题',
    `source_type`   VARCHAR(24)  NOT NULL DEFAULT 'text' COMMENT '来源类型: text/file/url/...',
    `source_ref`    VARCHAR(512) NULL COMMENT '来源引用(文件名/URL等)',
    `mime_type`     VARCHAR(128) NULL COMMENT 'MIME类型',
    `content`       LONGTEXT     NULL COMMENT '规范化正文',
    `content_hash`  CHAR(64)     NOT NULL COMMENT '正文SHA-256(幂等去重)',
    `version`       INT          NOT NULL DEFAULT 1 COMMENT '版本号(重建递增)',
    `status`        VARCHAR(16)  NOT NULL DEFAULT 'active' COMMENT '状态: active/indexing/failed/deleted',
    `chunk_count`   INT          NOT NULL DEFAULT 0 COMMENT '可检索子块数量',
    `created_at`    DATETIME(3)  NOT NULL COMMENT '创建时间',
    `updated_at`    DATETIME(3)  NULL COMMENT '更新时间',
    `deleted_at`    DATETIME(3)  NULL COMMENT '软删除时间',
    PRIMARY KEY (`id`),
    KEY `idx_kdoc_owner_status` (`owner_user_id`, `status`),
    KEY `idx_kdoc_visibility_collection` (`visibility`, `collection`),
    KEY `idx_kdoc_hash` (`owner_user_id`, `content_hash`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = 'AI知识库文档表';

-- ------------------------------------------------------------
-- 15. 知识库分块表（子块才向量化；parent 行仅作 Small-to-Big 上下文）
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `harness_knowledge_chunk` (
    `id`                VARCHAR(64)  NOT NULL COMMENT '分块ID(UUID=向量Document id, 仅子块)',
    `document_id`       VARCHAR(64)  NOT NULL COMMENT '所属文档ID',
    `owner_user_id`     BIGINT       NULL COMMENT '所属用户ID',
    `chunk_index`       INT          NOT NULL COMMENT '块序号(子块0..N; 父块0..M)',
    `parent_id`         VARCHAR(64)  NULL COMMENT '父块/章节ID(level=parent行)',
    `level`             VARCHAR(16)  NOT NULL DEFAULT 'child' COMMENT '层级: child(检索单元)/parent(上下文)',
    `content`           LONGTEXT     NOT NULL COMMENT '块正文',
    `content_hash`      CHAR(64)     NOT NULL COMMENT '块正文SHA-256',
    `char_count`        INT          NOT NULL COMMENT '字符数',
    `token_estimate`    INT          NULL COMMENT '估算token数',
    `title`             VARCHAR(255) NULL COMMENT '标题',
    `section_path`      VARCHAR(512) NULL COMMENT '章节路径(如 概述 > 安装)',
    `metadata_json`     TEXT         NULL COMMENT '白名单元数据(JSON)',
    `embedding_model`   VARCHAR(128) NULL COMMENT '嵌入模型',
    `embedding_version` VARCHAR(32)  NULL COMMENT '嵌入版本',
    `status`            VARCHAR(16)  NOT NULL DEFAULT 'active' COMMENT '状态: active/deleted',
    `created_at`        DATETIME(3)  NOT NULL COMMENT '创建时间',
    `updated_at`        DATETIME(3)  NULL COMMENT '更新时间',
    PRIMARY KEY (`id`),
    KEY `idx_kchunk_document` (`document_id`, `chunk_index`),
    KEY `idx_kchunk_parent` (`parent_id`),
    FULLTEXT KEY `ft_kchunk_content` (`title`, `content`) WITH PARSER ngram
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = 'AI知识库分块表';

-- ------------------------------------------------------------
-- 16. LLM Wiki 预编译页表（派生层；阶段 B 使用，源文档变更时置 stale）
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `harness_knowledge_wiki` (
    `id`               VARCHAR(64)  NOT NULL COMMENT 'Wiki页ID(UUID)',
    `owner_user_id`    BIGINT       NULL COMMENT '所属用户ID',
    `visibility`       VARCHAR(16)  NOT NULL DEFAULT 'shared' COMMENT '可见性: shared/private',
    `collection`       VARCHAR(128) NULL COMMENT '知识集合',
    `title`            VARCHAR(255) NOT NULL COMMENT '页面标题',
    `topic`            VARCHAR(255) NULL COMMENT '主题',
    `summary`          LONGTEXT     NULL COMMENT '摘要',
    `content`          LONGTEXT     NOT NULL COMMENT 'Markdown正文(含[1][2]引用)',
    `source_refs_json` LONGTEXT     NOT NULL COMMENT '来源引用JSON([{citationIndex,chunkId,documentId,contentHash,title,sectionPath,collection}])',
    `status`           VARCHAR(16)  NOT NULL DEFAULT 'active' COMMENT '状态: active/stale/archived',
    `version`          INT          NOT NULL DEFAULT 1 COMMENT '版本号',
    `last_built_at`    DATETIME(3)  NULL COMMENT '最后构建时间',
    `created_at`       DATETIME(3)  NOT NULL COMMENT '创建时间',
    `updated_at`       DATETIME(3)  NULL COMMENT '更新时间',
    PRIMARY KEY (`id`),
    KEY `idx_kwiki_scope` (`owner_user_id`, `status`, `visibility`),
    KEY `idx_kwiki_collection` (`collection`, `status`),
    FULLTEXT KEY `ft_kwiki` (`title`, `topic`, `summary`, `content`) WITH PARSER ngram
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = 'AI知识库LLM Wiki表';

-- 已有库升级：执行 migration_add_knowledge_v2.sql（建知识库三张表；幂等，Compose 的 mysql-migrate 也会自动执行）

-- ------------------------------------------------------------
-- 17. 全流程 Trace 事件表（append-only；一次 HTTP/Agent 请求一个 trace_id）
-- ------------------------------------------------------------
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

-- 已有库升级：执行 migration_add_trace_v1.sql（建 harness_trace_event 表；幂等，Compose 的 mysql-migrate 也会自动执行）

-- ------------------------------------------------------------
-- 18. Agent 评测体系 V1 表（eval_run / eval_trial）
-- ------------------------------------------------------------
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
    `experiment_id`   VARCHAR(36)  NULL COMMENT 'A/B 实验ID(UUID)',
    `experiment_name` VARCHAR(200) NULL COMMENT 'A/B 实验名称',
    `variant_name`    VARCHAR(64)  NULL COMMENT 'A/B variant 名称',
    `created_by`      BIGINT       NULL COMMENT '发起用户ID',
    `error_message`   TEXT         NULL COMMENT '运行失败/取消原因',
    `started_at`      DATETIME(3)  NULL COMMENT '开始时间',
    `finished_at`     DATETIME(3)  NULL COMMENT '结束时间',
    `created_at`      DATETIME(3)  NOT NULL COMMENT '创建时间',
    PRIMARY KEY (`id`),
    KEY `idx_eval_run_suite_created` (`suite_id`, `created_at`),
    KEY `idx_eval_run_status_created` (`status`, `created_at`),
    KEY `idx_eval_run_created` (`created_at`),
    KEY `idx_eval_run_experiment` (`experiment_id`)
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

-- 已有库升级：执行 migration_add_eval_v1.sql（建 eval_run / eval_trial 表；幂等，Compose 的 mysql-migrate 也会自动执行）
-- 已有库升级（P2 A/B 实验列）：执行 migration_add_eval_v5.sql（为 eval_run 增加 experiment_id/experiment_name/variant_name 与索引；幂等）

-- ------------------------------------------------------------
-- 19. MCP 服务器配置表（按 user_id 隔离；替代旧 .uct8086/mcp-servers/{userId}.json）
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `harness_mcp_server` (
    `id`          VARCHAR(64)  NOT NULL COMMENT 'MCP server id',
    `user_id`     BIGINT       NOT NULL COMMENT '所属用户ID',
    `name`        VARCHAR(200) NOT NULL COMMENT '显示名称',
    `type`        VARCHAR(32)  NOT NULL DEFAULT 'streamable-http' COMMENT '传输类型(streamable-http/sse)',
    `command`     VARCHAR(1000) NULL COMMENT '命令(预留)',
    `args_json`   LONGTEXT     NULL COMMENT '参数列表JSON',
    `url`         VARCHAR(1000) NULL COMMENT '服务URL',
    `enabled`     TINYINT(1)   NOT NULL DEFAULT 1 COMMENT '是否启用',
    `created_at`  DATETIME(3)  NOT NULL,
    `updated_at`  DATETIME(3)  NOT NULL,
    PRIMARY KEY (`id`),
    KEY `idx_mcp_server_user` (`user_id`),
    KEY `idx_mcp_server_user_name` (`user_id`, `name`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='MCP服务器配置表';

-- 已有库升级：执行 migration_add_mcp_v1.sql（建 harness_mcp_server 表；幂等，Compose 的 mysql-migrate 也会自动执行）

-- ------------------------------------------------------------
-- 20. 评测自定义/回灌用例表（B1：eval_custom_case）
-- ------------------------------------------------------------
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

-- 已有库升级：执行 migration_add_eval_v3.sql（建 eval_custom_case 表；幂等，Compose 的 mysql-migrate 也会自动执行）

-- ------------------------------------------------------------
-- 21. 评测 Canary 事件与告警记录表（B2：eval_canary_event）
-- ------------------------------------------------------------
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

-- 已有库升级：执行 migration_add_eval_v4.sql（建 eval_canary_event 表；幂等，Compose 的 mysql-migrate 也会自动执行）

-- ------------------------------------------------------------
-- 22. 工具调用日志 / 副作用幂等 journal 表（P0 batch 2B：harness_tool_invocation）
-- ------------------------------------------------------------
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

-- 已有库升级：执行 migration_add_tool_invocation_v1.sql（建 harness_tool_invocation 表；幂等，Compose 的 mysql-migrate 也会自动执行）

-- ------------------------------------------------------------
-- 23. LLM Judge 人工复核表（P2 阶段 B：eval_judge_review）
-- ------------------------------------------------------------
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

-- 已有库升级：执行 migration_add_eval_v6.sql（建 eval_judge_review 表；幂等，Compose 的 mysql-migrate 也会自动执行）

-- ------------------------------------------------------------
-- 24. 会话上下文压缩摘要表（可重建视图；原始 harness_message 仍是事实源）
-- ------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `harness_session_summary` (
    `id`                   BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    `session_id`           VARCHAR(64)  NOT NULL COMMENT '会话ID',
    `user_id`              BIGINT       NOT NULL COMMENT '所属用户ID(按用户隔离)',
    `version`              INT          NOT NULL COMMENT '同会话摘要版本(从1递增; 最新active=最大version)',
    `up_to_message_id`     BIGINT       NOT NULL DEFAULT 0 COMMENT 'checkpoint: 摘要覆盖到的最后一条原始消息ID',
    `summary_text`         LONGTEXT     NULL COMMENT '渲染后的摘要文本(注入Prompt用, 含Pinned critical facts)',
    `summary_json`         LONGTEXT     NULL COMMENT '结构化摘要JSON(goal/confirmedFacts/constraints/permissions/entities/decisions/toolResults/openQuestions/pinnedFacts)',
    `pinned_facts_json`    LONGTEXT     NULL COMMENT '关键事实数组JSON(pinnedFacts)',
    `token_count`          INT          NOT NULL DEFAULT 0 COMMENT '摘要文本估算token数',
    `source_message_count` INT          NOT NULL DEFAULT 0 COMMENT '本摘要累计覆盖的原始消息数',
    `model`                VARCHAR(128) NULL COMMENT '摘要LLM模型',
    `prompt_version`       VARCHAR(64)  NULL COMMENT '摘要Prompt版本(便于A/B与回放)',
    `duration_ms`          BIGINT       NULL COMMENT '压缩耗时(毫秒)',
    `created_at`           DATETIME(3)  NOT NULL COMMENT '创建时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_session_summary_session_version` (`session_id`, `version`),
    KEY `idx_session_summary_user_session` (`user_id`, `session_id`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT = '会话上下文压缩摘要表';

-- 已有库升级：执行 migration_add_context_summary_v1.sql（建 harness_session_summary 表；幂等，Compose 的 mysql-migrate 也会自动执行）
