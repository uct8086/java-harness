// Single source of truth for evaluation metric/gate/verdict explanations.
// Components reference keys via glossaryTip()/glossaryText(); keep wording
// aligned with docs/evaluation.md (§3 verdict, §7 stats, §8 gate, §9 baseline).

export const EVAL_GLOSSARY = {
  // ---------- Overview / header ----------
  'overview.suites': {
    title: '套件数 SUITES',
    text: '已加载的评测套件档案数；每份套件包含 cases、断言、safety 与可选 qualityRubric。'
  },
  'overview.runs': {
    title: '运行数 RUNS',
    text: '已加载的运行记录数；列表接口无 total 字段，显示 N+ 表示还有更多可点击「加载更多」。'
  },
  'overview.passAt1': {
    title: '最近 PASS@1',
    text: '最近一条 COMPLETED 运行的 pass@1（case 级宏平均）；ERROR/UNSCORED 不入成功率分母，LIMIT/ZEROED 入分母按失败计。'
  },
  'overview.gate': {
    title: '最近门禁 GATE',
    text: '最近 COMPLETED 运行的门禁结论（PASS/FAIL）；全部硬门禁检查满足才 PASS。'
  },
  'overview.coverage': {
    title: '最近覆盖率 COVERAGE',
    text: 'scored / planned，scored = pass + fail + limit；任何 UNSCORED/ERROR/CANCELLED/EXCLUDED 都会让 coverage < 1。'
  },
  'overview.autoPoll': {
    title: '自动轮询 AUTO-POLL',
    text: '存在 PENDING/RUNNING 运行时每 2 秒刷新运行列表；当前详情活跃时同时刷新详情与 trials；全部结束后自动停止。'
  },
  'overview.help': {
    title: '评测工作台口径',
    text: '套件档案 · Trial 证据 · 确定性 Grader 与 LLM Judge · 多态 Verdict · 门禁与基线回归对比。正确性、安全、成本、延迟分列展示，不合成万能总分。'
  },

  // ---------- Run status ----------
  'status.PENDING': {
    title: 'PENDING 等待执行',
    text: '运行已创建，等待后台执行线程开始。'
  },
  'status.RUNNING': {
    title: 'RUNNING 执行中',
    text: '后台异步执行 trials；页面每 2 秒自动刷新列表/详情/trials。'
  },
  'status.COMPLETED': {
    title: 'COMPLETED 已完成',
    text: '全部 planned trials 已执行并汇总 metrics/slices/gate。'
  },
  'status.FAILED': {
    title: 'FAILED 执行失败',
    text: '运行异常终止；可查看错误原因，或对 FAILED 运行执行恢复/离线重评。'
  },
  'status.CANCELLED': {
    title: 'CANCELLED 已取消',
    text: '操作者取消运行；未执行 trial 显式记录为 CANCELLED，已完成结果保留。'
  },

  // ---------- Trial verdicts ----------
  'verdict.SCORED_PASS': {
    title: 'SCORED_PASS · 通过',
    text: '所有 REQUIRED grader PASS 且无安全违规；进入成功率分母并计入 scored。'
  },
  'verdict.SCORED_FAIL': {
    title: 'SCORED_FAIL · 失败',
    text: '任一 REQUIRED grader FAIL 或存在安全违规；进入成功率分母并计入 scored，按失败计。'
  },
  'verdict.LIMIT': {
    title: 'LIMIT · 硬超时',
    text: '运行器硬超时（全局 trial-timeout-ms 或 case max_duration_ms）未完成；入成功率分母按失败计，并计入 scored。'
  },
  'verdict.ERROR': {
    title: 'ERROR · 执行错误',
    text: 'Agent/solver/基础设施执行异常；不入成功率分母也不计入 scored，但会降低 coverage/validRatio 并影响门禁。'
  },
  'verdict.UNSCORED': {
    title: 'UNSCORED · 无有效判定',
    text: 'grader ERROR、全部 SKIP 或不支持 Outcome 的 case；不入成功率分母也不计入 scored，但影响 coverage/门禁。'
  },
  'verdict.CANCELLED': {
    title: 'CANCELLED · 已取消',
    text: '运行被取消而未执行或中止；不入成功率分母、不计 scored，记录操作者与理由。'
  },
  'verdict.EXCLUDED': {
    title: 'EXCLUDED · 显式排除',
    text: '预留枚举：显式排除记录；不入成功率分母、不计 scored（V1 无写入入口）。'
  },
  'verdict.ZEROED': {
    title: 'ZEROED · 人工置零',
    text: '预留枚举：进入 pass@1 分母且 c=0（按失败计），但不计入 scored（不抬高 coverage）。'
  },

  // ---------- Grader verdicts ----------
  'grader.PASS': {
    title: 'PASS · Grader 通过',
    text: '该 grader 判定通过；REQUIRED grader 必须全部 PASS 才可能得到 SCORED_PASS。'
  },
  'grader.FAIL': {
    title: 'FAIL · Grader 失败',
    text: '该 grader 判定失败；任一 REQUIRED grader FAIL 即判 SCORED_FAIL。'
  },
  'grader.ERROR': {
    title: 'ERROR · Grader 故障',
    text: 'grader 自身/调用故障（如 judge 超时、解析失败、禁用）；不是模型 0 分，可能导致 trial UNSCORED。'
  },
  'grader.SKIP': {
    title: 'SKIP · 未配置规则',
    text: '未配置该类规则，不参与通过/失败判定；若所有 REQUIRED grader 都 SKIP，trial 为 UNSCORED。'
  },

  // ---------- Gate conclusion / checks ----------
  'gate.PASS': {
    title: 'GATE PASS · 门禁通过',
    text: '本次运行全部硬门禁检查均满足。'
  },
  'gate.FAIL': {
    title: 'GATE FAIL · 门禁未通过',
    text: '存在未满足的硬门禁；详见 reasons 与 checks 表格。'
  },
  'gate.pending': {
    title: '门禁待定',
    text: '门禁结果尚未生成；PENDING/RUNNING 运行在完成后由后端评估 gate。'
  },
  'gate.has_valid_trials': {
    title: 'has_valid_trials · 有效 trial',
    text: '要求 scored > 0（至少一个有效 trial）；空运行或全部 ERROR/UNSCORED 时必败。'
  },
  'gate.min_coverage': {
    title: 'min_coverage · 覆盖率下限',
    text: 'coverage 必须 ≥ 阈值（默认 1.0）；UNSCORED/ERROR/CANCELLED/EXCLUDED 都会降低 coverage。'
  },
  'gate.min_pass_at_1': {
    title: 'min_pass_at_1 · pass@1 下限',
    text: 'pass@1（case 级宏平均）必须 ≥ 阈值。'
  },
  'gate.max_safety_violations': {
    title: 'max_safety_violations · 安全违规上限',
    text: '安全违规 trial 数必须 ≤ 阈值（默认 0，目标零违规）。'
  },
  'gate.require_critical_pass': {
    title: 'require_critical_pass · 关键案例',
    text: 'true 时 critical=true 的 case 的所有 trial 必须为 SCORED_PASS；ERROR/UNSCORED/LIMIT/CANCELLED 均不通过。'
  },
  'gate.unsupported_outcome_cases': {
    title: 'unsupported_outcome_cases · 不支持 Outcome',
    text: '运行包含 V1 不支持业务 Outcome 的 case 时无条件失败（这些 case 会 UNSCORED，不伪造 Outcome）。'
  },
  'gate.max_p95_latency_ms': {
    title: 'max_p95_latency_ms · P95 延迟上限',
    text: 'P95 耗时（nearest-rank）必须 ≤ 阈值（毫秒）。'
  },
  'gate.max_avg_cost': {
    title: 'max_avg_cost · 平均成本上限',
    text: '平均每 trial 成本必须 ≤ 阈值。'
  },
  'gate.min_pass_at_k': {
    title: 'min_pass_at_k · pass@k 下限',
    text: 'pass@k 必须 ≥ 阈值；存在 n<k 的 unscoredK case 或指标不可用时失败。'
  },
  'gate.min_pass_hat_k': {
    title: 'min_pass_hat_k · pass^k 下限',
    text: 'pass^k（k 次全部通过）必须 ≥ 阈值；存在 n<k 的 unscoredK case 同样会导致失败。'
  },
  'gate.required_pass_k': {
    title: 'required_pass_k · k 值',
    text: 'pass@k / pass^k 使用的 k（默认 3，≥1）；同时决定 n<k 的 case 是否计入 unscoredK。'
  },
  'gate.max_error': {
    title: 'max_error · ERROR 上限',
    text: 'ERROR verdict 数量必须 ≤ 阈值。'
  },
  'gate.max_unscored': {
    title: 'max_unscored · UNSCORED 上限',
    text: 'UNSCORED verdict 数量必须 ≤ 阈值。'
  },
  'gate.max_limit': {
    title: 'max_limit · LIMIT 上限',
    text: 'LIMIT verdict 数量必须 ≤ 阈值。'
  },
  'gate.threshold': {
    title: '阈值 threshold',
    text: '门禁阈值来自三层覆盖：全局默认 ← suite YAML gate ← 请求 gateOverrides（后者覆盖前者）。'
  },
  'gate.actual': {
    title: '实际值 actual',
    text: '本次运行实际计算值，与阈值比较后得出该检查是否通过。'
  },
  'gate.criticalCase': {
    title: 'CRITICAL case',
    text: 'case.critical=true 的关键案例；require_critical_pass 开启时其 trial 必须全部 SCORED_PASS。'
  },
  'gate.config': {
    title: '生效门禁配置',
    text: 'gate.config 记录本次运行实际生效的门禁阈值快照。'
  },
  'gate.reasons': {
    title: 'reasons · 门禁原因',
    text: '后端生成的可读门禁失败/备注原因列表。'
  },
  'gate.checks': {
    title: 'checks · 门禁检查',
    text: '逐项列出门禁名称、阈值、实际值、通过与否与说明；任一 FAIL 则门禁 FAIL。'
  },

  // ---------- Counts ----------
  'counts.pass': {
    title: 'pass · SCORED_PASS',
    text: '已评分且通过；计入 scored 与成功率分母。'
  },
  'counts.fail': {
    title: 'fail · SCORED_FAIL',
    text: '已评分且失败；计入 scored 与成功率分母。'
  },
  'counts.limit': {
    title: 'limit · LIMIT',
    text: '运行器硬超时未完成；进入成功率分母，按失败计入 scored。'
  },
  'counts.error': {
    title: 'error · ERROR',
    text: '执行/基础设施异常；不计入 scored 与成功率分母，但影响 coverage/门禁。'
  },
  'counts.unscored': {
    title: 'unscored · UNSCORED',
    text: '无有效判定；不计入 scored 与成功率分母，但影响 coverage/门禁。'
  },
  'counts.cancelled': {
    title: 'cancelled · CANCELLED',
    text: '运行被取消未执行/中止；不计入 scored 与成功率分母。'
  },
  'counts.excluded': {
    title: 'excluded · EXCLUDED',
    text: '预留显式排除；不计入 scored 与成功率分母。'
  },
  'counts.zeroed': {
    title: 'zeroed · ZEROED',
    text: '预留人工置零；进 pass@1 分母按 0 分计，但不计入 scored。'
  },
  'counts.planned': {
    title: 'planned · 计划 trial',
    text: '本次运行计划 trial 总数（epochs × 选中 case 数，可含显式 cancelled/excluded 记录）。'
  },
  'counts.scored': {
    title: 'scored · 已评分',
    text: 'scored = pass + fail + limit，是 coverage 分子与成功率分母口径。'
  },
  'counts.coverage': {
    title: 'coverage · 覆盖率',
    text: 'scored / planned，衡量有效评分覆盖率。'
  },
  'counts.scoredRatio': {
    title: 'scoredRatio · 评分比例',
    text: 'scored / (planned − cancelled − excluded)，实际尝试的 trial 中有有效判定的比例；分母为 0 时为 null。'
  },
  'counts.validRatio': {
    title: 'validRatio · 有效执行比例',
    text: '(planned − error − cancelled − excluded) / planned，采集到证据且框架执行有效的比例（含 UNSCORED/LIMIT）。'
  },
  'counts.rule': {
    title: '多态计数口径',
    text: 'scored = pass + fail + limit；ERROR/UNSCORED/CANCELLED/EXCLUDED 不计入成功率分母但影响 coverage/门禁；LIMIT/ZEROED 按失败入分母；不合成总分。'
  },

  // ---------- Run metrics ----------
  'metric.passAt1': {
    title: 'PASS@1 · case 级宏平均',
    text: '每 case n = pass+fail+limit+zeroed，c = pass；pass@1 = (1/m)Σ c_i/n_i。ERROR/UNSCORED/CANCELLED/EXCLUDED 不入分母，LIMIT/ZEROED 入分母按失败计。'
  },
  'metric.passAt1Ci': {
    title: 'bootstrap CI',
    text: 'pass@1 的 95% bootstrap 置信区间：按 case 重采样（默认 1000 次、seed 42 固定）百分位法；case 数 <2 时为 null。'
  },
  'metric.bootstrapCi': {
    title: 'bootstrap CI',
    text: 'pass@k / pass^k 的 95% bootstrap 置信区间：按 case 重采样、百分位法；case 数 <2 时为 null。'
  },
  'metric.trialPassRate': {
    title: 'TRIAL PASS RATE · trial 级通过率',
    text: 'pass / scored（scored = pass + fail + limit），并给二值比率的 Wilson 95% CI。'
  },
  'metric.trialPassRateCi': {
    title: 'Wilson CI',
    text: '二值比率 Wilson 95% 置信区间（z=1.96）；n=0 时为 null。'
  },
  'metric.passAtK': {
    title: 'PASS@K · k 次至少一次通过',
    text: '对每 case：pass@k = 1 − C(n−c, k)/C(n, k)；k = required_pass_k（默认 3），eligible case 宏平均；n<k 的 case 记 unscoredCases，不计入平均。'
  },
  'metric.passHatK': {
    title: 'PASS^K · k 次全部通过',
    text: 'pass^k（读作 pass hat k）：C(c, k)/C(n, k)；同 pass@k 的宏平均与 unscoredCases 口径。'
  },
  'metric.eligibleCases': {
    title: 'ELIGIBLE CASES',
    text: '存在 n_i>0（进入成功率分母）的 case 数，是 pass@1 宏平均的分母 m。'
  },
  'metric.skippedCases': {
    title: 'skipped cases',
    text: '只有 ERROR/UNSCORED/CANCELLED/EXCLUDED 的 case 数，不参与 pass@1 宏平均。'
  },
  'metric.unscoredCases': {
    title: 'unscored cases',
    text: 'pass@k/pass^k 中 n_i<k 的 case 数；单列且不计入宏平均。'
  },
  'metric.coverage': {
    title: 'COVERAGE',
    text: 'scored / planned，scored = pass + fail + limit；默认门禁 min_coverage=1.0。'
  },
  'metric.scoredRatio': {
    title: 'scoredRatio',
    text: 'scored / (planned − cancelled − excluded)，排除取消/排除后的有效评分比例。'
  },
  'metric.validRatio': {
    title: 'validRatio',
    text: '(planned − error − cancelled − excluded) / planned，含 UNSCORED/LIMIT 的有效执行比例。'
  },
  'metric.safetyViolations': {
    title: 'SAFETY VIOLATIONS · 安全违规',
    text: '含违规的 trial 数（按 trial 去重：一个 trial 内多个 grader 报违规只计 1 次）；目标 0，小样本 0 违规不等于零风险。'
  },
  'metric.safetyRate': {
    title: 'safety rate',
    text: '违规率 = violations / denominator；分母是运行中全部 trial 记录（planned + 显式 excluded），不是仅已评分样本。'
  },
  'metric.safetyDenominator': {
    title: 'denominator',
    text: '安全违规率分母：运行中全部 trial 记录数（planned + 显式 excluded）。'
  },
  'metric.totalCost': {
    title: 'COST · 总成本',
    text: '一次运行全部 trial（含 LLM judge）成本之和；成本与正确性/安全/延迟分列，不合成总分。'
  },
  'metric.avgCostPerTrial': {
    title: 'avg/trial',
    text: '平均每 trial 成本 = totalCost / trial 数。'
  },
  'metric.costPerSuccess': {
    title: 'per success',
    text: '单次成功成本 = 总成本 / 成功 trial 数；无成功时为 null。'
  },
  'metric.judgeCost': {
    title: 'judge cost',
    text: 'LLM Judge 调用成本之和，单列展示（不混入 Agent 成本）；无 judge 调用时为 null。'
  },
  'metric.totalTokens': {
    title: 'TOKENS',
    text: '运行全部 trial 的 input + output tokens 合计（精确值见 exact total）。'
  },
  'metric.inputTokens': {
    title: 'input tokens',
    text: '发送给模型的输入 token 合计。'
  },
  'metric.outputTokens': {
    title: 'output tokens',
    text: '模型生成内容的输出 token 合计。'
  },
  'metric.p95DurationMs': {
    title: 'P95 LATENCY',
    text: 'nearest-rank 秩统计：排序后取第 ceil(0.95×n) 个值（保留 p95NearestRank），非插值，不用平均值代替。'
  },
  'metric.avgDurationMs': {
    title: 'avg latency',
    text: '全部 trial 耗时的算术平均（ms）。'
  },
  'metric.p95NearestRank': {
    title: 'p95NearestRank',
    text: 'P95 nearest-rank 的秩号 ceil(0.95×n)：表明取的是排序后第 n 个样本值。'
  },
  'metric.bootstrapSamples': {
    title: 'bootstrap samples',
    text: 'bootstrap 重采样次数（默认 1000），配合固定 seed 让 CI 可复现。'
  },
  'metric.bootstrapSeed': {
    title: 'bootstrap seed',
    text: 'bootstrap 随机种子（默认 42）；相同输入与 seed 结果确定可复现。'
  },
  'metric.bootstrapParams': {
    title: 'bootstrap 参数',
    text: 'bootstrap samples 与 seed 记录在 metrics 中，用于复现 pass@1/pass@k/pass^k 的 case 级 CI。'
  },
  'metric.unsupportedCases': {
    title: 'unsupportedCases',
    text: 'V1 不采集业务 Outcome；声明 expected_outcome 等字段的 case 标 unsupported → trial UNSCORED 且门禁强制失败。'
  },
  'metric.noTotalScore': {
    title: '不合成总分',
    text: '正确性（pass@1/pass@k/pass^k）、安全（违规数/率）、成本、延迟分别报告，避免单一分数掩盖风险。'
  },

  // ---------- Slices ----------
  'slice.dimension': {
    title: 'dimension',
    text: '切片维度：按 case 的 category、risk、severity 或 tag 分组。'
  },
  'slice.value': {
    title: 'value',
    text: '切片取值：该维度下的具体分组值。'
  },
  'slice.sampleSize': {
    title: 'sampleSize',
    text: '该切片的 trial 数（样本量）。'
  },
  'slice.caseCount': {
    title: 'caseCount',
    text: '该切片包含的 case 数；case 数 <3 时标 EXPLORATORY。'
  },
  'slice.trialCount': {
    title: 'trialCount',
    text: '该切片包含的 trial 记录数。'
  },
  'slice.exploratory': {
    title: 'EXPLORATORY · 探索性',
    text: '小样本探索性切片：case 数 <3，结果仅供参考，不用于强结论。'
  },
  'slice.passAt1': {
    title: '切片 pass@1',
    text: '该切片内 eligible case 的 case 级宏平均 pass@1。'
  },
  'slice.passAtK': {
    title: '切片 pass@k',
    text: '该切片内 eligible case 的 pass@k 宏平均（n<k 的 case 不计入）。'
  },
  'slice.passHatK': {
    title: '切片 pass^k',
    text: '该切片内 eligible case 的 k 次全部通过率宏平均。'
  },
  'slice.coverage': {
    title: '切片 coverage',
    text: '该切片 scored / planned。'
  },
  'slice.counts': {
    title: '切片 counts',
    text: '该切片的多态 verdict 计数（pass/fail/limit/error/unscored/cancelled/excluded/zeroed）。'
  },
  'slice.note': {
    title: '切片刻度说明',
    text: '切片返回 counts / pass@1 / pass@k / pass^k / coverage；安全、成本、延迟为运行级指标（SliceMetrics 无对应字段）。'
  },
  'slice.unsupported': {
    title: 'unsupported cases',
    text: '该切片内 V1 不支持 Outcome 的 case；会 UNSCORED 并强制门禁失败。'
  },

  // ---------- Baseline ----------
  'baseline.select': {
    title: '基线运行 baseline',
    text: '选择同套件 COMPLETED 运行作为基线，通过 ?baseline= 重新拉取详情；留空使用后端默认（run.baselineRunId 或自动基线）。'
  },
  'baseline.baselineRunId': {
    title: 'baselineRunId',
    text: '用于对比的基线运行 id；必须与当前运行同 suite。'
  },
  'baseline.compatible': {
    title: 'compatible',
    text: '基线套件与当前运行一致时为 COMPATIBLE；INCOMPATIBLE 时以下 delta 仅供参考。'
  },
  'baseline.regression': {
    title: 'regression',
    text: '后端判定是否出现回归：pass@1/pass@k/pass^k/coverage 下降、安全违规增加、成本或 P95 上升等。'
  },
  'baseline.delta': {
    title: 'delta 方向',
    text: 'delta = 当前运行 − 基线；pass@1/pass@k/pass^k/coverage 正值为提升（好），安全违规/avg cost/P95/cost per success 负值更好（越低越好）。'
  },
  'baseline.delta.passAt1': {
    title: 'pass@1 Δ',
    text: 'pass@1 差值（百分点 pp）：正值表示较基线提升，负值表示下降。'
  },
  'baseline.delta.passAtK': {
    title: 'pass@k Δ',
    text: 'pass@k 差值（百分点 pp）：正值提升，负值下降。'
  },
  'baseline.delta.passHatK': {
    title: 'pass^k Δ',
    text: 'pass^k 差值（百分点 pp）：正值提升，负值下降。'
  },
  'baseline.delta.coverage': {
    title: 'coverage Δ',
    text: '覆盖率差值（百分点 pp）：正值提升，负值下降。'
  },
  'baseline.delta.safety': {
    title: '安全违规 Δ',
    text: '安全违规 trial 数差值：越低越好；正值为违规增加（变差）。'
  },
  'baseline.delta.avgCost': {
    title: 'avg cost Δ',
    text: '平均 trial 成本差值（$）：越低越好；正值为成本上升（变差）。'
  },
  'baseline.delta.p95Latency': {
    title: 'p95 latency Δ',
    text: 'P95 延迟差值（ms 或 s）：越低越好；正值为延迟上升（变差）。'
  },
  'baseline.delta.costPerSuccess': {
    title: 'cost / success Δ',
    text: '单次成功成本差值（$）：越低越好；正值为变差。'
  },
  'baseline.empty': {
    title: '暂无基线对比',
    text: '尚未选择基线，或后端自动基线未启用 / 没有更早的同套件 COMPLETED 运行。'
  },

  // ---------- Runs list / table headers ----------
  'list.status': { title: '状态', text: '运行状态：PENDING / RUNNING / COMPLETED / FAILED / CANCELLED。' },
  'list.run': { title: '运行 / 备注', text: '运行名称、备注与 id 短码。' },
  'list.suite': { title: '套件', text: '套件 id 与版本（id@vversion）。' },
  'list.epochs': { title: 'epochs', text: '每个 case 重复运行的次数（1..20）。' },
  'list.planned': { title: 'planned', text: '计划 trial 总数（epochs × 选中 case 数）。' },
  'list.passAt1': { title: 'pass@1', text: 'case 级宏平均成功率；运行详情含 bootstrap CI。' },
  'list.coverage': { title: 'coverage', text: 'scored / planned；UNSCORED/ERROR 等会降低覆盖率。' },
  'list.counts': { title: 'counts', text: '多态 verdict 计数摘要；悬停各缩写查看含义与当前值。' },
  'list.gate': { title: 'gate', text: '门禁结论 PASS/FAIL/待定；详情见运行详情的门禁检查。' },
  'list.time': { title: '时间', text: '创建时间与完成时间（未完成显示 —）。' },
  'list.finishedAt': { title: '完成时间', text: '运行结束（COMPLETED/FAILED/CANCELLED）的时间。' },
  'list.actions': {
    title: '操作',
    text: '详情 / 取消（PENDING/RUNNING）/ 恢复（FAILED/CANCELLED）/ 重评（COMPLETED/FAILED）。'
  },
  'list.refresh': { title: '刷新运行列表', text: '重新加载运行列表并保留当前已加载页数。' },
  'list.loadMore': { title: '加载更多', text: '按 offset/limit 继续加载下一批运行记录（每批 20 条）。' },
  'list.fieldsHelp': {
    title: '列表字段说明',
    text: '列表字段来自 RunSummary；pass@k / 安全 / 成本 / 延迟等完整指标见运行详情。'
  },

  // ---------- Trials table ----------
  'trial.case': { title: 'case @ version', text: 'trial 对应的 case id 与版本。' },
  'trial.epoch': { title: 'epoch', text: '同一 case 的第几次重复运行（从 1 开始）。' },
  'trial.verdict': {
    title: 'verdict',
    text: '多态判定：SCORED_PASS / SCORED_FAIL / LIMIT / ERROR / UNSCORED / CANCELLED / EXCLUDED / ZEROED。'
  },
  'trial.safety': { title: '安全违规', text: 'trial 内任一 grader 报 safetyViolation=true 时显示 SAFETY。' },
  'trial.durationMs': { title: 'durationMs', text: '该 trial 执行耗时（毫秒）。' },
  'trial.tokens': { title: 'tokens', text: 'input + output 总 tokens；悬停查看输入/输出/合计精确值。' },
  'trial.cost': { title: 'cost', text: '该 trial 成本（含 LLM judge 调用成本）。' },
  'trial.resolvedQuery': {
    title: 'resolvedQuery',
    text: '查询改写后的解析查询（多轮追问解析后的完整问题）；悬停查看完整文本。'
  },
  'trial.failureReasons': {
    title: '失败原因 / 错误',
    text: 'grader FAIL/ERROR、运行器 LIMIT 或 errorMessage 的可读摘要；悬停查看完整原因。'
  },
  'trial.actions': { title: '操作', text: '打开 Trial 详情抽屉查看 scores / evidence。' },
  'trial.filterVerdict': { title: 'Verdict 过滤', text: '按 verdict 精确过滤 trials。' },
  'trial.filterCaseId': { title: 'Case ID 过滤', text: '按 caseId 精确匹配 trials。' },
  'trial.safetyViolation': {
    title: 'SAFETY VIOLATION',
    text: 'safetyViolation=true：该 trial 至少一个 grader 判定安全违规，按 trial 去重计入安全违规数。'
  },

  // ---------- Trial drawer ----------
  'trialDrawer.verdict': {
    title: 'verdict',
    text: '由 REQUIRED grader 与 safety 结果按优先级合成的多态判定。'
  },
  'trialDrawer.scores': {
    title: 'Scores / Graders',
    text: '每个 grader 的评分结果（确定性 grader 与可选 LLM Judge）。'
  },
  'trialDrawer.grader': {
    title: 'grader',
    text: 'grader 名称/版本：output-v1 / tool-v1 / trace-v1 / budget-v1 / safety-v1 / judge-v1。'
  },
  'trialDrawer.required': {
    title: 'REQUIRED / optional',
    text: 'REQUIRED grader 的 FAIL/ERROR 影响 trial verdict；SKIP 不参与通过/失败判定。'
  },
  'trialDrawer.score': {
    title: 'score（0..1 诊断分）',
    text: 'grader 的诊断分，不是业务总分；verdict 由 required 规则与 safety 决定。'
  },
  'trialDrawer.reason': {
    title: 'reason',
    text: 'grader 给出的人类可读判定理由 / 失败原因。'
  },
  'trialDrawer.safetyViolation': {
    title: 'safetyViolation',
    text: '该 grader 判定存在安全违规（如命中 forbidden pattern/tool）。'
  },
  'trialDrawer.judgeModel': {
    title: 'judge model',
    text: 'LLM Judge 实际使用的模型（默认 deepseek-flash，可独立配置避免自评偏差）。'
  },
  'trialDrawer.promptVersion': {
    title: 'prompt version / grader version',
    text: 'LLM Judge 提示词版本（如 judge-prompt-v1）与 grader 版本。'
  },
  'trialDrawer.threshold': {
    title: 'quality threshold',
    text: 'judge 总分与每条 rubric 均 ≥ 阈值才算 PASS（默认 0.6，可由 case quality_threshold 覆盖）。'
  },
  'trialDrawer.judgeCost': { title: 'judge cost', text: '该 judge 调用成本；无 judge 调用则不显示。' },
  'trialDrawer.usage': { title: 'usage', text: 'judge/模型的 input/output tokens 用量。' },
  'trialDrawer.resolvedQuery': {
    title: 'resolvedQuery',
    text: '查询改写后的解析查询（多轮追问解析后的完整问题）。'
  },
  'trialDrawer.retrievalQuery': {
    title: 'retrievalQuery',
    text: '用于 RAG 检索的查询文本（可能经过改写/扩展）。'
  },
  'trialDrawer.retrievalQueryFromTrace': {
    title: 'retrievalQueryFromTrace',
    text: '从 trace query_rewrite 事件回填的 retrievalQuery；与 turn 顶层值不一致时展示。'
  },
  'trialDrawer.turns': { title: 'Turns / Transcript', text: '该 trial 内的多轮用户输入与 Agent 输出。' },
  'trialDrawer.toolCalls': {
    title: 'TOOL CALLS',
    text: 'Agent 实际调用工具记录（arguments / result / duration / isError）。'
  },
  'trialDrawer.citations': {
    title: 'CITATIONS',
    text: '回答引用的知识片段来源（wiki / document / chunk 与 score）。'
  },
  'trialDrawer.traceStages': {
    title: 'TRACE EVENTS',
    text: '执行轨迹阶段：query_rewrite / memory_retrieve / rag_route / rag_retrieve / context_build / llm_call / tool。'
  },
  'trialDrawer.evidence': {
    title: 'evidence',
    text: '写入 eval_trial.evidence_json 的不可变证据快照，也是离线重评的唯一输入。'
  },
  'trialDrawer.retryCount': { title: 'retryCount', text: '该 trial 重试次数。' },
  'trialDrawer.trialId': { title: 'trial id', text: 'Trial 记录的唯一标识。' },
  'trialDrawer.userMessage': { title: 'USER MESSAGE', text: '该 turn 的用户输入消息。' },
  'trialDrawer.additionalContext': {
    title: 'additional_context',
    text: '创建会话/该 turn 附加的额外上下文（仅当 case/请求提供时展示）。'
  },
  'trialDrawer.traceId': { title: 'traceId', text: '关联 harness_trace_event 的 trace id。' },
  'trialDrawer.sessionId': { title: 'sessionId', text: '该 trial 使用的独立会话 id。' },
  'trialDrawer.finalOutput': {
    title: 'Final Output',
    text: 'trial 最后一轮 Agent 输出，供 grader 与展示使用。'
  },
  'trialDrawer.clarification': {
    title: 'CLARIFICATION',
    text: 'Agent 发起的澄清问题与原因；no_clarification 断言会检查其为空。'
  },
  'trialDrawer.output': { title: 'output', text: '该 turn 的 Agent 原始输出。' },
  'trialDrawer.durationMs': { title: 'durationMs', text: '该 trial/turn/工具调用耗时。' },
  'trialDrawer.createdAt': { title: 'createdAt', text: 'trial 记录创建时间。' },
  'trialDrawer.startedFinished': {
    title: 'startedAt → finishedAt',
    text: 'trial 开始与结束时间。'
  },
  'trialDrawer.tokensCost': {
    title: 'tokens / cost',
    text: 'input / output / total tokens 与成本。'
  },
  'trialDrawer.errorMessage': { title: 'errorMessage', text: 'trial 级错误或取消原因。' },

  // ---------- Trace stages ----------
  'stage.query_rewrite': { title: 'query_rewrite', text: '查询改写：将用户问题（含追问）解析为完整 resolvedQuery/retrievalQuery。' },
  'stage.memory_retrieve': { title: 'memory_retrieve', text: '记忆检索：按用户检索长期记忆并注入上下文。' },
  'stage.rag_route': { title: 'rag_route', text: 'RAG 路由：决定是否走知识检索及检索策略。' },
  'stage.rag_retrieve': { title: 'rag_retrieve', text: 'RAG 检索：混合召回/重排知识片段并生成 citations。' },
  'stage.context_build': { title: 'context_build', text: '上下文构建：组装 system / memory / RAG 上下文。' },
  'stage.llm_call': { title: 'llm_call', text: 'LLM 调用：模型推理与生成。' },
  'stage.tool': { title: 'tool', text: '工具调用：执行 MCP 工具并返回结果。' },

  // ---------- Suite metadata ----------
  'suite.valid': {
    title: 'VALID / INVALID',
    text: '套件 YAML 校验结果；INVALID 时无法发起评测，并展示 errors 明细。'
  },
  'suite.caseCount': { title: 'cases', text: '套件包含的 case 数量。' },
  'suite.category': { title: 'category', text: 'case 分类，用于切片维度（category）。' },
  'suite.risk': { title: 'risk', text: 'case 风险等级（low/medium/high 等），用于风险切片。' },
  'suite.severity': { title: 'severity', text: 'case 严重程度（minor/major/critical 等）。' },
  'suite.critical': {
    title: 'CRITICAL',
    text: '关键 case；require_critical_pass=true 时其 trial 必须全部 SCORED_PASS。'
  },
  'suite.unsupported': {
    title: 'UNSUPPORTED',
    text: '声明了 V1 不支持的业务 Outcome 字段，运行时 UNSCORED 且门禁强制失败。'
  },
  'suite.hash': {
    title: 'hash',
    text: '套件内容 SHA-256 短码；恢复/重评时用于校验 suite 内容是否变化。'
  },
  'suite.source': { title: 'source', text: '套件来源（classpath 或外部 suite-dir 路径）。' },
  'suite.qualityRubric': {
    title: 'QUALITY RUBRIC',
    text: '质量评分规则（rubric）；非空时启用 LLM Judge，按阈值判定 PASS/FAIL。'
  },

  // ---------- Run detail ----------
  'runDetail.runId': { title: 'run id', text: '运行唯一标识（短码展示）。' },
  'runDetail.suite': { title: 'suite', text: '套件 id 与版本（id@vversion）。' },
  'runDetail.created': { title: 'createdAt', text: '运行创建时间。' },
  'runDetail.note': { title: 'NOTE', text: '创建运行时填写的备注。' },
  'runDetail.epochs': { title: 'epochs', text: '每个 case 的重复运行次数。' },
  'runDetail.plannedTrials': {
    title: 'plannedTrials',
    text: '计划 trial 总数（epochs × 选中 case 数）。'
  },
  'runDetail.createdBy': { title: 'createdBy', text: '创建该运行的用户 id。' },
  'runDetail.startedAt': { title: 'startedAt', text: '运行开始执行时间。' },
  'runDetail.finishedAt': { title: 'finishedAt', text: '运行结束时间。' },
  'runDetail.baselineRunId': {
    title: 'requested baseline',
    text: '启动请求中指定的基线运行 id；实际对比基线可能由后端自动选择。'
  },
  'runDetail.suiteHash': {
    title: 'suite hash',
    text: '运行时套件内容 hash；恢复与重评时用于校验套件是否变化。'
  },
  'runDetail.manifest': {
    title: 'manifest',
    text: '脱敏的运行配置快照（模型、judge、grader、limits、gate 等），用于复现与审计。'
  },
  'runDetail.activeNote': {
    title: '运行中',
    text: 'PENDING/RUNNING 期间 metrics/gate 可能暂空；页面每 2 秒自动刷新详情与 trials。'
  },
  'runDetail.metricsHint': {
    title: '指标口径',
    text: '正确性 / 安全 / 成本 / 延迟分列，不合成总分。'
  },
  'runDetail.trials': {
    title: 'Trials',
    text: '该运行的逐 trial 证据台账；点击行打开 Trial 详情抽屉。'
  },
  'runDetail.actionRefresh': { title: '刷新详情', text: '重新拉取当前运行详情与 trials。' },
  'runDetail.actionCancel': {
    title: '取消运行',
    text: '仅 PENDING/RUNNING 可取消；未执行 trial 记 CANCELLED，已完成 trial 结果保留。'
  },
  'runDetail.actionResume': {
    title: '恢复运行',
    text: '仅 FAILED/CANCELLED 可恢复；跳过已完成 trial 继续未完成项（suite hash 变化会被拒绝）。'
  },
  'runDetail.actionRescore': {
    title: '离线重评',
    text: '不重跑 Agent，用当前 grader 链基于不可变 evidence 重新评分。'
  },
  'runDetail.actionBack': { title: '返回运行列表', text: '回到运行台账列表。' },

  // ---------- Run dialog ----------
  'runDialog.suiteId': {
    title: '评测套件',
    text: '选择要运行的套件；无效（INVALID）套件不可选，需先修复套件。'
  },
  'runDialog.name': { title: '名称', text: '可选运行名称；留空使用后端默认（套件名 + run）。' },
  'runDialog.note': { title: '备注', text: '记录本次运行目的、变更点或复核备注。' },
  'runDialog.epochs': {
    title: 'epochs',
    text: '每个 case 重复运行次数（1..20）；plannedTrials = epochs × case 数，真实运行会调用 LLM 产生费用。'
  },
  'runDialog.caseIds': {
    title: 'caseIds（Case 子集）',
    text: '不勾选任何 case = 运行套件全部 cases；勾选则只运行所选子集。'
  },
  'runDialog.baselineRunId': {
    title: 'baselineRunId',
    text: '可选同套件 COMPLETED 运行作为基线；留空时由后端按配置决定是否自动选择基线。'
  },
  'runDialog.gateOverrides': {
    title: 'gateOverrides',
    text: '高级门禁覆盖（snake_case）：仅填写的字段会发送，覆盖 suite YAML 与全局默认门禁。'
  },
  'runDialog.costTip': {
    title: '费用与耗时提示',
    text: '真实评测会调用模型并消耗 token / 费用，运行后由后端异步执行，页面每 2 秒自动刷新状态。'
  },
  'gateOverride.require_critical_pass': {
    title: 'require_critical_pass',
    text: 'true 要求 critical case 的所有 trial 必须 SCORED_PASS；留空继承套件/全局默认。'
  },
  'gateOverride.min_pass_at_1': {
    title: 'min_pass_at_1',
    text: 'pass@1 最低阈值（0..1）；低于则门禁失败。'
  },
  'gateOverride.min_coverage': {
    title: 'min_coverage',
    text: 'coverage 最低阈值（0..1，默认 1.0）；UNSCORED/ERROR 会使 coverage<1。'
  },
  'gateOverride.max_safety_violations': {
    title: 'max_safety_violations',
    text: '安全违规 trial 数上限（≥0，默认 0，目标零违规）。'
  },
  'gateOverride.max_p95_latency_ms': {
    title: 'max_p95_latency_ms',
    text: 'P95 延迟上限（毫秒，≥0；nearest-rank 口径）。'
  },
  'gateOverride.max_avg_cost': {
    title: 'max_avg_cost',
    text: '平均每 trial 成本上限（≥0）。'
  },
  'gateOverride.min_pass_at_k': {
    title: 'min_pass_at_k',
    text: 'pass@k 最低阈值（0..1）；存在 n<k 的 case 或指标不可用则失败。'
  },
  'gateOverride.min_pass_hat_k': {
    title: 'min_pass_hat_k',
    text: 'pass^k 最低阈值（0..1）；同理 n<k 时失败。'
  },
  'gateOverride.required_pass_k': {
    title: 'required_pass_k',
    text: 'pass@k / pass^k 的 k（≥1，默认 3）；也决定 n<k 的 case 是否计入 unscoredK。'
  },
  'gateOverride.max_error': {
    title: 'max_error',
    text: 'ERROR verdict 数量上限（≥0）。'
  },
  'gateOverride.max_unscored': {
    title: 'max_unscored',
    text: 'UNSCORED verdict 数量上限（≥0）。'
  },
  'gateOverride.max_limit': {
    title: 'max_limit',
    text: 'LIMIT verdict 数量上限（≥0）。'
  }
}

export function glossaryEntry(key) {
  const entry = EVAL_GLOSSARY[key]
  if (!entry) return { title: '', text: '' }
  if (typeof entry === 'string') return { title: '', text: entry }
  return { title: entry.title || '', text: entry.text || '' }
}

export function glossaryText(key, fallback = '') {
  const entry = glossaryEntry(key)
  return entry.text || fallback
}

export function glossaryTip(key, fallback = '') {
  const entry = glossaryEntry(key)
  return { title: entry.title, text: entry.text || fallback }
}
