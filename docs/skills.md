# Skills 体系（渐进加载 + Skill Tree + 召回重排）

技能（Skill）是可按需加载的 Markdown 知识资产，分为两类：

- **系统技能**：`<workingDirectory>/.uct8086/skills/*.md`，启动时加载，全用户共享；
- **用户技能**：PostgreSQL `harness_skill` 表，按用户隔离，通过 `POST /api/skills` 写入。

Skills 体系的目标是在技能数量增长时保持命中率与 Prompt 预算可控：

1. **渐进加载（Progressive Disclosure）**：System Prompt 只注入技能目录，不再注入全部技能全文；全文通过 `skill_load(name)` 按需读取。
2. **触发场景描述**：用 `whenToUse` 描述「什么时候用」，而不是用 `description` 描述「是什么」。
3. **Skill Tree 分层路由**：按 `category → subcategory → 技能` 组织并分组展示/过滤。
4. **负样本（When NOT To Use）**：用 `whenNotToUse` 明确边界；用于展示与 LLM 排除依据，不参与关键词/向量正例召回。
5. **召回 + 重排（Retrieve + Rerank）**：关键词/可选 Embedding 粗排召回 Top-K，再由 LLM 精排 Top-N，任何失败自动降级。

---

## 1. Frontmatter 格式

系统技能 `.md` 文件与用户技能内容都支持 YAML frontmatter。旧格式（只有 `name` / `description`）继续有效：

```markdown
---
name: ppt-generator
description: 负责生成 PPT
---
# PPT 生成指南
...
```

新格式建议显式填写触发场景、负样本与分类：

```markdown
---
name: ppt-generator
description: 制作汇报材料、融资路演、季度总结与演示文稿
when_to_use: 当用户要求制作汇报材料、融资路演、季度总结或演示文稿时使用
when_not_to_use: 用户只是询问数据口径、计算公式或纯文本改写时不要使用
category: 办公/演示文稿
tags: [ppt, 汇报, 路演, 季度总结]
---
# PPT 生成指南
...
```

### 字段说明

| 字段 | 必填 | 说明 |
|------|------|------|
| `name` | 是 | 技能名（trim 后非空，≤ 128 字符）；旧技能未写时用文件名 |
| `description` | 建议 | 简短描述（≤ 512 字符）；作为 `whenToUse` 的回退值 |
| `when_to_use` | 建议 | 触发场景（「当用户……时使用」）。别名：`whenToUse`、`triggers`（也支持 `triggers:` 下的 `- item` 列表） |
| `when_not_to_use` | 可选 | 负样本/排除边界。别名：`whenNotToUse` |
| `category` | 可选 | 技能大类；支持 `领域/子类` 简写自动拆分为 `category` + `subcategory`；缺省归「未分类」 |
| `subcategory` | 可选 | 技能子类；别名：`sub_category`；缺省归「未分类」 |
| `tags` | 可选 | 逗号/列表形式；参与关键词召回加权 |

兼容规则：

- 旧技能没有 `whenToUse` 时，自动回退为 `description`；
- `whenNotToUse` 可以为空（目录/工具中显示「未指定」）；
- `category` / `subcategory` 缺省为「未分类」；
- 旧 frontmatter 的其它键仍保留在 `metadata` 中，不影响加载。

---

## 2. 描述写「触发场景」（Good / Bad）

模型做技能路由时看的是「用户问题是否命中触发场景」。描述「是什么」通常无法区分相似技能，容易被负样本或泛化词误召回。

### Bad（低效）

```yaml
name: ppt-generator
description: 负责生成 PPT
```

问题：太短、过于宽泛，没有说明用户说什么时应该触发；「生成」对几乎所有写作类问题都匹配。

### Good（高效）

```yaml
name: ppt-generator
description: 制作汇报材料、融资路演、季度总结与演示文稿
when_to_use: 当用户要求制作汇报材料、融资路演、季度总结或演示文稿时使用
when_not_to_use: 用户只是询问数据口径、计算公式或纯文本改写时不要使用
category: 办公/演示文稿
```

写作要点：

- 用「当用户……时使用」的句式写出**真实触发语句/同义场景**；
- 把容易混淆的近邻问题写进 `when_not_to_use`；
- `description` 与 `when_to_use` 不要互相矛盾；两者都可被检索；
- 写入/注册时若 `description` 过短（< 8 字符）或在 24 字符内只包含「负责/生成/工具/助手/general/help」等宽泛词，会打 `WARN` 日志提示改写，但**不会**拒绝请求。

---

## 3. Skill Tree 组织

目录按 `category → subcategory → 技能` 构建树并分组注入：

```text
### 分类：办公 / 子类：演示文稿
- **ppt-generator** (系统技能)
  - 触发场景: 当用户要求制作汇报材料、融资路演、季度总结或演示文稿时使用
  - 不适用于: 用户只是询问数据口径、计算公式或纯文本改写时不要使用
```

技能较多时，Prompt 只展示候选技能（同样按树分组）以及一段「全部技能分类概览」（大类/子类及数量）；`skill_search` 也支持按 `category`（大类、子类或 `大类/子类`）过滤。

分类字段可来自 frontmatter（`category: 办公/演示文稿`）或 API `POST /api/skills` 的可选字段。

---

## 4. 渐进加载与 Agent 工具

System Prompt 中只注入「技能目录区块」：

- 名称、来源（系统/用户）
- 触发场景（`whenToUse`）
- 不适用边界（`whenNotToUse`）
- 分类（`category / subcategory`）
- 使用提示：`skill_load(name)` 读取全文，`skill_search(query, topK?, category?)` 检索目录

**永远不会把全部技能全文注入 Prompt。**

### `skill_load(name)`

- 读取系统技能或**当前用户自己的**用户技能全文（不能越权读取其他用户技能）；
- 返回头部包含来源、分类、触发场景、`whenNotToUse`、字符数；
- 全文超过 `uct8086.ai.skills.max-skill-content-chars`（默认 12000）时截断并明确标注；
- 未找到 / 缺少参数 / 无法解析用户时返回错误结果，不抛异常。

### `skill_search(query, topK?, category?)`

- 在（系统 + 当前用户）技能目录上做粗排检索，返回目录条目（名称、触发场景、不适用边界、分类、来源），**不返回全文**；
- `topK` 默认 `search-default-top-k`（5），上限 `tool-search-max-top-k`（20）；
- `category` 支持大类、子类或 `大类/子类` 过滤；
- 确认适用后应调用 `skill_load(name)` 读取全文。

### 工具门控

- `uct8086.ai.skills.tools-enabled=false` 或 `uct8086.ai.skills.enabled=false` 时，`HarnessCoreAutoConfiguration.registerTools` 不注册 `skill_load` / `skill_search`（与 memory 工具门控一致）；
- 工具关闭时 Prompt 仍只注入目录（并提示工具未启用），不会退化为全文注入。

### 推荐使用流程

```text
1. Agent 读取注入的技能目录（按 Skill Tree 分组，含触发场景与不适用边界）
2. 命中某个技能 → 调用 skill_load(name) 读取完整步骤后执行
3. 目录未覆盖或不确定 → 调用 skill_search(query, category?) 扩大检索
4. 根据 whenNotToUse 排除不适用技能，避免误用
```

---

## 5. 召回 + 重排流程

`SkillRouter` 在每次构建 System Prompt 时被调用（`AgentEngine` 传入多轮改写后的 `resolvedQuery`）：

### 5.1 目录加载

`SkillRegistry.listAvailableSkills(userId)` = 系统技能 + 当前用户技能；同名时用户技能覆盖系统技能。

### 5.2 小技能数直出（`auto-inject-threshold`）

技能总数 `<= auto-inject-threshold`（默认 12）时，跳过粗排/LLM 重排，直接注入完整 Skill Tree 目录（仍受 `max-skills-in-prompt` 与 `max-index-chars` 预算约束）。

### 5.3 粗排召回（`SkillRetriever`）

- 对 `name` / `description` / `whenToUse` / `category` / `subcategory` / `tags` 做加权关键词匹配（英文词 + 中文 bigram）；
- **不把 `whenNotToUse` 当正例召回**（仅用于排除与展示）；
- 可选叠加 Embedding 余弦相似度（`ollamaEmbeddingModel`，`embedding-enabled` + `embedding-weight`）；
- Embedding 被禁用、Bean 不存在、调用异常或维度不一致时自动降级为纯关键词，不阻塞请求；
- 输出 Top `recall-top-k`（默认 10）。

### 5.4 精排（`SkillReranker`）

- 条件：`rerank-enabled=true` 且 `rerank-llm-enabled=true` 且候选非空；
- 将候选摘要（`name` / `description` / `whenToUse` / `whenNotToUse` / `category`）与用户问题交给 LLM，要求返回严格 JSON：`{"selected":[{"name":"...","reason":"..."}]}`；
- `whenNotToUse` 作为排除依据提供给 LLM；
- 严格校验返回名称必须属于候选集，未知名称丢弃；重复名称去重；最多保留 `rerank-top-n`（默认 5）；
- **降级**：配置关闭、超时（`rerank-timeout-ms` 默认 8000ms）、调用异常、JSON 解析失败、全部名称非法或空结果 → 返回空，Router 使用粗排结果；
- **成本**：若响应带 usage，尽量通过 `CostTracker.record(userId, "skill-routing", usage)` 记录到伪 session `skill-routing`；失败仅日志告警。

### 5.5 注入

- 选中候选技能按 Skill Tree 分组展示（名称、来源、触发场景、不适用边界）+ 分类概览；
- 受 `max-skills-in-prompt`（默认 12）与 `max-index-chars`（默认 4000）双重预算限制，超限截断并标注；
- `progressive-disclosure=false` 时走静态目录模式（`mode=catalog`），不做召回/LLM 重排，但仍只注入有预算的目录而非全文。

---

## 6. 配置项（`uct8086.ai.skills.*`）

| 配置项 | 默认值 | 说明 |
|--------|--------|------|
| `enabled` | `true` | Skills 注入/路由总开关；false 时跳过技能区块与技能工具 |
| `progressive-disclosure` | `true` | true：树/召回/重排；false：仅静态 Skill Tree 目录（无召回/LLM） |
| `tools-enabled` | `true` | 是否注册 `skill_load` / `skill_search` 工具 |
| `auto-inject-threshold` | `12` | 技能数 ≤ 阈值时直接注入完整树，跳过 LLM 重排 |
| `max-index-chars` | `4000` | 注入技能目录区块的硬字符预算 |
| `max-skills-in-prompt` | `12` | 注入目录最多展示的技能条数 |
| `max-skill-content-chars` | `12000` | `skill_load` 返回内容的最大字符数（超出截断） |
| `recall-top-k` | `10` | 粗排召回候选数 |
| `rerank-enabled` | `true` | 是否启用 LLM 精排（失败自动降级） |
| `rerank-llm-enabled` | `true` | 是否允许真正发起 LLM 精排调用 |
| `rerank-top-n` | `5` | LLM 精排最多选中的技能数 |
| `rerank-timeout-ms` | `8000` | LLM 精排超时（毫秒），超时降级为粗排结果 |
| `embedding-enabled` | `true` | 粗排是否尝试 Embedding 语义相似度（失败降级关键词） |
| `embedding-weight` | `2.0` | Embedding 余弦相似度在混合分中的权重 |
| `search-default-top-k` | `5` | `skill_search` 未传 `topK` 时的默认值 |
| `tool-search-max-top-k` | `20` | `skill_search` 允许的 `topK` 上限 |

---

## 7. API 兼容

既有接口的旧字段与旧请求保持兼容：

- `GET /api/skills`：返回当前用户技能列表；旧字段 `name` / `description` / `content` / `sourcePath` / `metadata` 不变，新增可空字段 `whenToUse` / `whenNotToUse` / `category` / `subcategory`（旧技能读取时 `whenToUse` 回退 `description`，分类回退「未分类」）。
- `POST /api/skills`：旧请求体 `{name, description, content}` 仍可用；新增可选字段 `whenToUse`、`whenNotToUse`、`category`、`subcategory`。写入前统一做规范化与校验：
  - `name` trim 后为空或超过 128 字符 → 400（`IllegalArgumentException`）；
  - 其它字段 trim 并截断到长度上限；`whenToUse` 为空时回退 `description`；
  - `category: "领域/子类"` 自动拆分；
  - `description` 过泛仅打 WARN 日志，不拒绝请求。
- `GET /api/skills/{name}`：旧行为不变（按当前用户查询），返回结构兼容。
- `PATCH /api/skills/{name}`（`PUT` 同语义别名）：只更新当前用户某条用户技能的元数据/分类，请求体字段全部可选：
  - 字段：`description`、`whenToUse`、`whenNotToUse`、`category`、`subcategory`；`name`、`content`、`metadata` 不可通过该接口修改（始终保留原值）。
  - **部分更新（patch）语义**：字段缺省 / `null` = 不修改原值；显式传空字符串则按规范化规则处理：
    - `category` / `subcategory` 为空 → 「未分类」；
    - `whenNotToUse` 为空 → `null`（不指定排除边界）；
    - `whenToUse` 为空 → 回退为当前/更新后的 `description`；
    - `description` 为空 → 允许（空描述）。
  - 只传 `category` 时保留原 `description` / `content` / `whenToUse` / `whenNotToUse` / `subcategory` / `metadata`；`category` 传入 `"大类/子类"` 简写仍由 `Skill.splitCategory` 拆分（未显式提供 `subcategory` 时，简写中的子类覆盖原有子类）。
  - 保留 `id`、`createdAt`、原 `content` 与 `metadata_json`，`updatedAt` 更新为当前时间；日志输出 `[SKILL-UPDATE]`（userId/name/category/subcategory）。
  - 成功返回更新后的 `Skill`（200）；按 `(userId, name)` 查找，不创建新技能、不跨用户。
  - 技能不存在（或属于其他用户）→ `404 {"error":"not_found","message":"技能不存在: <name>"}`；空请求体 / name 非法（空或超过 128 字符）→ `400 {"error":"bad_request","message":"..."}`。
  - `POST /api/skills` 契约不变（仍可 upsert 完整技能），`whenToUse` 读取现有值回退 `metadata` / `description` 的规则保持。

### 7.1 Web 前端（技能分类/元数据编辑）

`web/src/views/SkillsView.vue` + `web/src/components/skills/SkillEditDialog.vue` 提供分类与结构化元数据的完整编辑入口：

- **卡片**：展示 `category / subcategory`（「未分类」弱化显示；子类与类别相同或为「未分类」时只显示一次，不重复「未分类 / 未分类」），并可按分类筛选（下拉选项由当前列表 computed 派生，筛选失效时自动回退全部分类）。每张卡片带「编辑」按钮（`@click.stop`，不触发打开详情）。
- **编辑弹窗**（`AppModal`，标题「编辑技能分类与路由」）：技能名只读等宽展示；可编辑 `category`、`subcategory`、`description`、`whenToUse`、`whenNotToUse`；`content` 只读保留，不在本次编辑范围。已有分类/子类通过 `<datalist>` 建议，可自由输入；支持在 `category` 输入 `大类/子类` 简写（失焦/提交时自动拆分到两栏）。提交调用 `PATCH /api/skills/{name}`（只发送上述 5 个字段），成功用返回的 `Skill` 替换列表项与抽屉选中项并 Toast「已更新技能分类/信息」；失败 Toast 显示后端 `message`，404 时提供「刷新列表」动作。
- **详情抽屉**：新增元数据区块（name 等宽、分类/子类、description、whenToUse、whenNotToUse，空值有占位说明），下方保留 Markdown 正文预览；底部提供「编辑分类/信息」按钮。
- **新增技能弹窗**：在原有 name/description/content 基础上补齐可选字段 `category`、`subcategory`、`whenToUse`、`whenNotToUse`（含 `datalist` 建议与简写拆分提示），提交给 `POST /api/skills`；旧字段调用保持兼容。
- **前端 API**（`web/src/api/client.js`）：新增 `updateSkillMeta(name, payload)`（`PATCH /api/skills/{name}`，payload 仅含要修改的字段），`addSkill(name, description, content, extra?)` 向后兼容旧三参数调用。

---

## 8. 持久化与迁移

`harness_skill` 表新增列：

```sql
ALTER TABLE `harness_skill`
    ADD COLUMN `when_to_use`     LONGTEXT     NULL AFTER `metadata_json`,
    ADD COLUMN `when_not_to_use` LONGTEXT     NULL AFTER `when_to_use`,
    ADD COLUMN `category`        VARCHAR(128) NULL AFTER `when_not_to_use`,
    ADD COLUMN `subcategory`     VARCHAR(128) NULL AFTER `category`;
```

- 新库：直接执行 `docker/postgres/init/03-business-schema.sql`（已包含 v2 列，幂等）。
- 已有 PostgreSQL 卷：执行 `docker/postgres/migrate.sh`（幂等应用 01~04 并校验；不删已有数据）；旧 MySQL 数据用 `scripts/migrate-mysql-to-postgres.py` 迁移。
- 读取回退：`SkillRegistry` 读取旧行时，若新列为 NULL，会从 `metadata_json` 中的 `when_to_use` / `whenToUse` / `triggers`、`when_not_to_use` / `whenNotToUse`、`category`、`subcategory` / `sub_category` 回退；再无则 `whenToUse → description`、分类 →「未分类」。
- `SkillMapper` 使用 `SELECT *` 自定义查询，旧库未迁移前仍可读取（写入需先执行迁移）。
- `SkillRegistry.getAllContents()` 仅为旧调用方保留，`AgentEngine` 已不再使用（不再注入全文）。

---

## 9. 排障

| 现象 | 排查 |
|------|------|
| Prompt 中没有技能区块 | 检查 `uct8086.ai.skills.enabled=true`；确认技能目录 `.uct8086/skills/*.md` 已加载或用户技能存在；查看 `[SKILL-INJECT]` / `[SKILL-ROUTER]` 日志 |
| Agent 不调用 `skill_load` | 检查 `tools-enabled=true` 且工具列表包含 `skill_load` / `skill_search`；查看 `Skipping skill tool` 日志 |
| 技能命中率低 | 把 `description` 改写为触发场景并填写 `when_to_use`、同义词/标签；用 `when_not_to_use` 排除近邻场景；确认分类正确 |
| 误召回不相关技能 | 检查是否有过泛的 `description`/`when_to_use` 或共享 bigram；用 `when_not_to_use` 写清边界（注意：负样本词不会作为正例召回） |
| LLM 重排未生效 | 检查 `rerank-enabled` / `rerank-llm-enabled`；查看 `[SKILL-RERANK]` 日志的 timeout / invalid JSON / unknown name 降级原因 |
| Embedding 慢或失败 | 查看 `[SKILL-RETRIEVE] embedding failed` 日志；可设 `embedding-enabled=false` 使用纯关键词 |
| 迁移后读写异常 | 确认已执行 `migration_add_skills_v2.sql`，表 `harness_skill` 存在 4 个新列 |

相关文档：

- [configuration.md](./configuration.md)（完整配置表）
- [skillhub-persistence.md](./skillhub-persistence.md)（SkillHub 技能持久化脚本）
- [deployment.md](./deployment.md)（部署与已有库迁移）
