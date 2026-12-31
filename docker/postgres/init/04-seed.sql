-- ============================================================
-- UCT8086-AI 初始 seed（PostgreSQL 方言，幂等可重复执行）
-- ------------------------------------------------------------
-- 默认角色：ROLE_USER / ROLE_ADMIN / ROLE_EVAL
-- 默认账号：admin / admin123（ROLE_ADMIN）
--          Cruise / 321432（ROLE_USER，源库 id=3）
--          mofete / mofete123（ROLE_EVAL，评测专用）
-- 幂等：ON CONFLICT (name/username) DO NOTHING/UPDATE，不覆盖已存在账号密码。
-- 说明：seed 显式使用与源 MySQL 一致的 ID（admin=1, Cruise=3, mofete=4；role 1/2/3），
--       使新库/已有卷与迁移数据在 ID/外键关联上完全对齐，随后重置序列。
-- ============================================================

INSERT INTO auth_role (id, name, description) VALUES
    (1, 'ROLE_USER', '普通用户'),
    (2, 'ROLE_ADMIN', '管理员'),
    (3, 'ROLE_EVAL', '评测专用用户')
ON CONFLICT (name) DO UPDATE SET description = EXCLUDED.description;

-- 默认管理员账号：admin / admin123（BCrypt；首次部署后请尽快修改密码）
INSERT INTO auth_user (id, username, password_hash, display_name, enabled, created_at, updated_at)
VALUES (1, 'admin', '$2a$10$z4Wu9NFQg7C5a8KwL6hZeehUcsK0U.OvseVTOJBic162lTe3uI0Nm', '系统管理员', TRUE, LOCALTIMESTAMP(3), LOCALTIMESTAMP(3))
ON CONFLICT (username) DO NOTHING;

INSERT INTO auth_user_role (user_id, role_id)
SELECT u.id, r.id
FROM auth_user u, auth_role r
WHERE u.username = 'admin' AND r.name = 'ROLE_ADMIN'
ON CONFLICT (user_id, role_id) DO NOTHING;

-- 默认普通用户：Cruise / 321432
INSERT INTO auth_user (id, username, password_hash, display_name, enabled, created_at, updated_at)
VALUES (3, 'Cruise', '$2a$10$dcPsx28TUC1XoVXlycFT5.Pg9OhB2.0Adf7VNAHl9aFVhthsQvAgy', 'Cruise', TRUE, LOCALTIMESTAMP(3), LOCALTIMESTAMP(3))
ON CONFLICT (username) DO NOTHING;

INSERT INTO auth_user_role (user_id, role_id)
SELECT u.id, r.id
FROM auth_user u, auth_role r
WHERE u.username = 'Cruise' AND r.name = 'ROLE_USER'
ON CONFLICT (user_id, role_id) DO NOTHING;

-- 评测专用账号：mofete / mofete123（ROLE_EVAL）
INSERT INTO auth_user (id, username, password_hash, display_name, enabled, created_at, updated_at)
VALUES (4, 'mofete', '$2a$10$n8uaOPrlq75HZvT0EpKY6eC8fAhJVR3E1Qy/PLS7Vph3xnDA5Ex52', '评测专用账号', TRUE, LOCALTIMESTAMP(3), LOCALTIMESTAMP(3))
ON CONFLICT (username) DO NOTHING;

INSERT INTO auth_user_role (user_id, role_id)
SELECT u.id, r.id
FROM auth_user u, auth_role r
WHERE u.username = 'mofete' AND r.name = 'ROLE_EVAL'
ON CONFLICT (user_id, role_id) DO NOTHING;

-- 重置自增序列到当前最大 ID，避免后续插入主键冲突
SELECT setval(pg_get_serial_sequence('auth_role', 'id'),
              COALESCE((SELECT MAX(id) FROM auth_role), 0) + 1, FALSE);
SELECT setval(pg_get_serial_sequence('auth_user', 'id'),
              COALESCE((SELECT MAX(id) FROM auth_user), 0) + 1, FALSE);
