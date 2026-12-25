-- ============================================================
-- 增量迁移：MCP 服务器配置持久化（MySQL）
--   - 新增 harness_mcp_server（按 user_id 隔离的 MCP server 配置）
-- 适用：已经建过库、尚无 harness_mcp_server 表的数据库
-- 执行：mysql -u root -p uct8086_ai < migration_add_mcp_v1.sql
-- 说明：
--   1) 本脚本只做 CREATE TABLE IF NOT EXISTS，可重复执行（幂等）；仍建议先备份。
--   2) 新库直接执行 init.sql 即可（已包含本表），无需执行本脚本。
--   3) Docker Compose bundled 模式部署时 mysql-migrate 会自动检测缺表并执行本脚本
--      （见 docker/mysql/migrate.sh 的 table_exists 分支）；外部/宿主机 MySQL 需手工执行一次。
--   4) 旧版 .uct8086/mcp-servers/{userId}.json 配置会在后端启动时自动导入本表
--      （仅当该用户在 DB 中尚无任何 MCP 配置时导入，旧文件只读保留不删除）。
-- ============================================================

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
