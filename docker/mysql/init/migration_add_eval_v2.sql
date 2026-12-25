-- ============================================================
-- 增量迁移：Agent 评测体系 V2（评测专用用户与权限隔离 seed）
--   - 新增角色 ROLE_EVAL（描述：评测专用用户）
--   - 新增评测专用账号 mofete / mofete123（display_name：评测专用账号，BCrypt 哈希）
--   - 关联 mofete -> ROLE_EVAL
-- 适用：已经建过库、缺少评测专用用户/角色的数据库（含已执行 init.sql 的旧库）。
-- 执行（宿主机/外部 MySQL 手工执行一次，可重复执行）：
--   mysql -h 127.0.0.1 -P 3306 -u root -p uct8086_ai < docker/mysql/init/migration_add_eval_v2.sql
-- 说明：
--   1) 本脚本只做幂等 seed（INSERT ... ON DUPLICATE KEY UPDATE），可安全重复执行。
--   2) 不覆盖已存在的 mofete 用户密码/显示名（ON DUPLICATE KEY UPDATE username=username），
--      如需重置密码请手工 UPDATE auth_user SET password_hash=... WHERE username='mofete'。
--   3) 新库直接执行 init.sql 即可（已包含同内容 seed），无需执行本脚本。
--   4) Docker Compose bundled 模式部署时 mysql-migrate 会自动检测并执行本脚本
--      （见 docker/mysql/migrate.sh）；外部/宿主机 MySQL 需手工执行一次。
--   5) 创建后请立即登录验证（mofete / mofete123）；生产环境建议修改初始密码。
-- ============================================================

INSERT INTO `auth_role` (`name`, `description`) VALUES
    ('ROLE_EVAL', '评测专用用户')
ON DUPLICATE KEY UPDATE `description` = VALUES(`description`);

INSERT INTO `auth_user` (`username`, `password_hash`, `display_name`, `enabled`, `created_at`, `updated_at`)
VALUES ('mofete', '$2a$10$n8uaOPrlq75HZvT0EpKY6eC8fAhJVR3E1Qy/PLS7Vph3xnDA5Ex52', '评测专用账号', 1, NOW(3), NOW(3))
ON DUPLICATE KEY UPDATE `username` = `username`;

INSERT INTO `auth_user_role` (`user_id`, `role_id`)
SELECT u.id, r.id FROM `auth_user` u, `auth_role` r
WHERE u.username = 'mofete' AND r.name = 'ROLE_EVAL'
ON DUPLICATE KEY UPDATE `user_id` = `user_id`;
