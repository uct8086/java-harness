-- ============================================================
-- 增量迁移：Skills 体系 v2（渐进加载 / 触发场景 / Skill Tree / 负样本 / 召回+重排）
--   - harness_skill 增加 when_to_use / when_not_to_use / category / subcategory
-- 适用：已经用旧版 init.sql 建过 harness_skill 表的数据库
-- 执行：mysql -u root -p uct8086_ai < migration_add_skills_v2.sql
-- 说明：
--   1) 本脚本只执行一次，ALTER TABLE 非幂等；执行前请先备份数据库。
--   2) 旧数据保留：新列均为 NULL；读取时自动回退：
--        - 无 when_to_use 时回退 description；
--        - 无 when_not_to_use 时为空（目录/工具显示「未指定」）；
--        - 无 category/subcategory 时归「未分类」。
--   3) 旧代码写入的 metadata_json 若包含 when_to_use/whenToUse/triggers、
--      when_not_to_use/whenNotToUse、category、subcategory/sub_category，
--      新代码读取旧行时也会回退解析这些字段。
--   4) 新库直接执行 init.sql 即可（已包含 v2 列），无需执行本脚本。
-- ============================================================

ALTER TABLE `harness_skill`
    ADD COLUMN `when_to_use`     LONGTEXT     NULL COMMENT '触发场景(何时使用)' AFTER `metadata_json`,
    ADD COLUMN `when_not_to_use` LONGTEXT     NULL COMMENT '负样本(何时不要使用)' AFTER `when_to_use`,
    ADD COLUMN `category`        VARCHAR(128) NULL COMMENT '技能大类(Skill Tree)' AFTER `when_not_to_use`,
    ADD COLUMN `subcategory`     VARCHAR(128) NULL COMMENT '技能子类(Skill Tree)' AFTER `category`;
