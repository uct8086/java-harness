-- ============================================================
-- 增量迁移：知识库 / RAG v2 底座（阶段 A）
--   - 新增 harness_knowledge_document（文档真相源）
--   - 新增 harness_knowledge_chunk（分块；含 ngram FULLTEXT 索引）
--   - 新增 harness_knowledge_wiki（LLM Wiki 派生层，阶段 B 使用）
-- 适用：已经用旧版 init.sql 建过库、尚无知识库表的数据库
-- 执行：mysql -u root -p uct8086_ai < migration_add_knowledge_v2.sql
-- 说明：
--   1) 本脚本只做 CREATE TABLE IF NOT EXISTS，可重复执行（幂等）；
--      仍建议执行前备份数据库。
--   2) 新库直接执行 init.sql 即可（已包含这三张表），无需执行本脚本。
--   3) Docker Compose 部署时 mysql-migrate 会自动检测缺表并执行本脚本
--      （见 docker/mysql/migrate.sh 的 table_exists 分支）；外部 MySQL 手工执行一次即可。
--   4) 旧 vector_store 中无 type=knowledge 的历史知识向量不会自动迁移，
--      升级后请通过 POST /api/knowledge/ingest 重新摄取。
-- ============================================================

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
