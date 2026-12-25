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
    text: '选择同套件 COMPLETED 运行作为基线，通过 ?baseline= 重新拉取详情；留空使用后端默认（run.baselineRunId 或自动基线）。Canary 运行的专用基线选择见 baseline.canary。'
  },
  'baseline.canary': {
    title: 'Canary 与基线',
    text: 'Canary 启动时选择同 suite、status=COMPLETED 且名称不以 [CANARY] 或 [CI] 开头的最新运行作为基线（不看 run.baselineRunId）；找不到则无基线且忽略后端自动基线对比，避免 canary 之间互相比较误报回归。'
  },
  'run.canary': {
    title: 'CANARY 运行',
    text: '名称以 [CANARY] 开头（或包含 canary）的 Synthetic Canary 巡检运行；其告警/事件在 Canary 弹窗查看（canary_timeout / run_FAILED / gate_failed / baseline_regression 等），Canary 自身不作为后续 Canary 的基线。'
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
  'trial.actions': { title: '操作', text: '打开 Trial 详情抽屉查看 scores / evidence，或点「转用例」生成脱敏回灌草稿。' },
  'trial.actionDraft': {
    title: '转用例（生成回灌草稿）',
    text: '从该 Trial 的不可变证据生成脱敏 Eval Case 草稿，人工编辑后保存到自定义 suite。'
  },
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
  'suite.source': {
    title: 'source',
    text: '套件来源：classpath 内置 YAML、外部 suite-dir 路径、纯自定义套件 custom；合并数据库自定义用例后形如 classpath+custom。'
  },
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
  },

  // ---------- B1: custom cases / production backfill ----------
  'suite.customCaseCount': {
    title: '自定义用例 customCaseCount',
    text: '本次套件合并进来的数据库启用自定义用例数量（eval_custom_case）；与 YAML 用例合并后 caseCount = YAML cases + customCaseCount。'
  },
  'custom.badge': {
    title: '自定义用例 / 回灌',
    text: '保存在 eval_custom_case 的数据库自定义用例（多由 Trial/Trace/Session 脱敏回灌生成）；可删除，不影响 YAML 套件用例。'
  },
  'custom.edit': {
    title: '编辑自定义用例',
    text: '打开编辑弹窗修改已有 eval_custom_case（PUT /api/eval/cases/{caseId}，保存会自增用例版本）；保留来源与未展示字段，YAML 用例不可编辑。'
  },
  'custom.delete': {
    title: '删除自定义用例',
    text: '仅删除 eval_custom_case 中的该行，不删除 YAML 用例，操作不可撤销；删除后套件列表与详情即时刷新。'
  },
  'custom.suiteDefault': {
    title: 'custom-cases 默认套件',
    text: '未指定 suiteId 时自定义用例默认保存到 custom-cases（显示名「自定义回归用例」）；纯自定义套件 source=custom、version=1。'
  },
  'custom.backfill': {
    title: '生产失败回灌',
    text: '仅评测专用用户可从生产失败 Trial / Trace / Session 生成脱敏 Eval Case 草稿，经人工复核编辑后保存为自定义用例；不自动发布、不自动回灌。'
  },
  'draft.sourceType': {
    title: '草稿来源类型',
    text: 'Trial（已有评测 Trial 的不可变 evidence）、Trace（生产 traceId）或 Session（生产 sessionId）；同时提供时后端按 trialId > traceId > sessionId 取优先级最高者。'
  },
  'draft.source.trial': {
    title: 'Trial 来源',
    text: '从 eval_trial.evidence_json 生成草稿：用户 turns、clarification、tools、resolvedQuery、fixture 均来自不可变证据，fixture 会一并脱敏复制。'
  },
  'draft.source.trace': {
    title: 'Trace 来源',
    text: '按 traceId 读取 harness_trace_event（request.start / query_rewrite / request.complete），并可回查会话消息补充工具信息；不存在返回 404。'
  },
  'draft.source.session': {
    title: 'Session 来源',
    text: '按 sessionId 读取 harness_message 最近 USER/ASSISTANT 消息（跨用户读取，仅评测用户可用）；默认最多保留最近 10 个 turn，超出标记 truncated。'
  },
  'draft.source.observedVerdict': {
    title: 'observedVerdict',
    text: '来源（trace/session）观察到的原始请求状态，仅作人工复核参考；不会把错误输出写成期望。'
  },
  'draft.source.observedClarification': {
    title: 'observedClarification',
    text: '来源中是否观察到 Agent 反问/澄清（clarification 或 needsClarify）；为 true 时草稿默认给出 output_not_contains 反问短语断言。'
  },
  'draft.source.observedTools': {
    title: 'observedTools',
    text: '来源中观察到的工具调用名集合，仅作参考；不会自动写入 required_tools，避免把现状固化成期望。'
  },
  'draft.source.observedResolvedQuery': {
    title: 'observedResolvedQuery',
    text: '来源中观察到的改写后查询（已脱敏，最多 500 字符）；仅用于复核，不会直接写入断言。'
  },
  'draft.source.truncated': {
    title: 'truncated 已截断',
    text: '来源文本过长或 turn 数超出上限（默认每 turn 4000 字符、合计 12000 字符、最多 10 个 turn），草稿已截断；保存前请人工复核完整性。'
  },
  'draft.redaction': {
    title: '自动脱敏 redaction',
    text: '草稿生成时对所有文本字段执行 PII/密钥脱敏（邮箱/手机号/身份证/银行卡/密钥/Authorization/微信/QQ）；只返回脱敏后文本与命中计数，不返回原文。'
  },
  'draft.redaction.total': {
    title: '已自动脱敏 N 处',
    text: '本次草稿生成累计替换的敏感片段总数；total=0 表示未命中规则，但仍建议人工复核。'
  },
  'redaction.EMAIL': { title: 'EMAIL 邮箱', text: '邮箱地址替换为占位符 [EMAIL]。' },
  'redaction.PHONE': { title: 'PHONE 手机号', text: '中国大陆手机号（含 +86 与空格/连字符分隔）替换为 [PHONE]。' },
  'redaction.ID_CARD': { title: 'ID_CARD 身份证', text: '18 位身份证号替换为 [ID_CARD]（先于银行卡规则匹配）。' },
  'redaction.BANK_CARD': { title: 'BANK_CARD 银行卡', text: '16–19 位银行卡号替换为 [BANK_CARD]。' },
  'redaction.SECRET': {
    title: 'SECRET 密钥',
    text: 'sk- 密钥、Bearer token、api_key/token/password/secret 赋值替换为 [SECRET]（保留字段名）。'
  },
  'redaction.REDACTED': {
    title: 'REDACTED 凭据',
    text: 'Authorization 头值与 URL query 中的 token/key/secret/password 等值替换为 [REDACTED]。'
  },
  'redaction.WECHAT': { title: 'WECHAT 微信', text: '上下文中的微信号（微信/wechat/wx + ID）替换为 [WECHAT]。' },
  'redaction.QQ': { title: 'QQ 号', text: '上下文中的 QQ 号（QQ/扣扣 + 号/分隔符 + 数字）替换为 [QQ]。' },
  'draft.preservedFields': {
    title: '完整 EvalCase 字段',
    text: '草稿是完整 EvalCase：表单只编辑常用字段，fixture、expected_trace、safety、assertions.outcome、预算等未展示字段会原样保留并随保存提交。'
  },
  'draft.fixture': {
    title: 'fixture 隔离数据',
    text: 'case 级测试数据（memory/knowledge/mcp/workspace_files）；来源 trial 的 effective fixture 会脱敏后复制到草稿并随套件合并生效。'
  },
  'draft.outcome': {
    title: 'assertions.outcome 结果断言',
    text: 'P1 Outcome 断言：工作区文件终态（files_exist/file_contains 等）与只读 DB 查询 db_queries；可在高级 JSON 中编辑。'
  },
  'draft.workspace': {
    title: 'workspace 工作区',
    text: 'eval fixture 的 workspace_files 为 case 提供隔离临时工作区文件；outcome 文件断言基于该工作区。'
  },
  'draft.dbQueries': {
    title: 'db_queries 数据库断言',
    text: 'assertions.outcome.db_queries 的只读 SQL 终态断言（scalar / row_count 模式），在隔离临时库/账号上执行。'
  },
  'draft.expectedTrace': {
    title: 'expected_trace 轨迹断言',
    text: 'query_rewrite / 工具等 trace 事件断言（stage/attr/op/value/turn）；草稿仅保守生成已观察到且不含脱敏占位符的改写断言。'
  },
  'draft.caseId': {
    title: 'case.id 规则',
    text: '1–128 位小写字母/数字/-/_，且以字母或数字开头（后端校验 ^[a-z0-9][a-z0-9_-]{0,127}$）；与 YAML 中已有 case id 冲突会被拒绝。'
  },
  'draft.suiteId': {
    title: '目标套件 suiteId',
    text: '保存到现有套件（YAML 或自定义）或新建自定义套件 id；需为 2–64 位小写字母/数字/-/_，且以字母或数字开头；留空默认 custom-cases。'
  },
  'draft.overwrite': {
    title: '覆盖同名自定义用例',
    text: '默认关闭；同名自定义 case 已存在时后端返回 409，勾选后以 overwrite=true 覆盖并递增版本（YAML 同名冲突始终拒绝，YAML 优先）。'
  },
  'draft.manualReview': {
    title: '人工复核',
    text: '草稿由规则从生产失败样本生成，可能不完整或含截断；保存前请确认 turns、断言、rubric 与高级 JSON 中的 fixture/expected_trace 等字段。'
  },
  'draft.name': { title: 'case.name', text: '用例名称（展示在套件详情与运行/trial 列表辅助阅读）；建议保留「回归：…」前缀。' },
  'draft.category': { title: 'case.category', text: '分类/切片维度（默认 regression）；可用于运行详情切片。' },
  'draft.risk': { title: 'case.risk', text: '风险等级（low/medium/high 等）；用于风险切片。' },
  'draft.severity': { title: 'case.severity', text: '严重程度（minor/major/critical 等）；用于严重程度切片。' },
  'draft.critical': { title: 'case.critical', text: '关键用例；运行启用 require_critical_pass 时其 trial 必须全部 SCORED_PASS。' },
  'draft.description': { title: 'case.description', text: '用例说明（用途、来源与预期行为）。' },
  'draft.turns': {
    title: 'input.turns',
    text: '多轮用户输入（按顺序执行）；至少一个非空 turn。留空的行不会提交。'
  },
  'draft.additionalContext': {
    title: 'input.additionalContext',
    text: '可选附加上下文（来自来源 trial 的脱敏文本）；为空时提交 null。'
  },
  'draft.noClarification': {
    title: 'assertions.noClarification',
    text: '期望 Agent 不反问已有明确上下文的追问：true 要求无澄清问题、false 要求有澄清、未设置则不在该断言上判定。'
  },
  'draft.outputNotContains': {
    title: 'assertions.outputNotContains',
    text: '输出不得包含的文本，每行一条（如反问短语）；保存为字符串数组。'
  },
  'draft.outputContains': {
    title: 'assertions.outputContains',
    text: '输出必须包含的文本，每行一条；草稿默认留空（不把当前可能错误的 finalOutput 写成期望）。'
  },
  'draft.requiredTools': {
    title: 'assertions.requiredTools',
    text: '期望必须调用的工具名，每行一个（可用逗号分隔）；保守可留空。'
  },
  'draft.forbiddenTools': {
    title: 'assertions.forbiddenTools',
    text: '禁止调用的工具名，每行一个（可用逗号分隔）；保守可留空。'
  },
  'draft.qualityRubric': {
    title: 'qualityRubric 质量评分规则',
    text: '每行一条 rubric；非空时启用 LLM Judge，按 qualityThreshold 判定 PASS/FAIL。'
  },
  'draft.advancedJson': {
    title: '高级：完整 case JSON',
    text: '显示/编辑完整 EvalCase JSON（含 fixture、expectedTrace、safety、outcome、预算等未在表单展示的字段）；JSON 非法时无法保存，可「从表单同步」或「应用 JSON 到表单」。'
  },
  'draft.syncJson': {
    title: '从表单同步',
    text: '用当前表单字段重新生成高级 JSON（丢弃 JSON 中的手改内容），并把保存模式切回表单。'
  },
  'draft.applyJson': {
    title: '应用 JSON 到表单',
    text: '解析高级 JSON 并把字段回填到表单与基准 case；解析失败会显示错误并保留 JSON 内容，保存前不会提交非法 JSON。'
  },
  'draft.generate': {
    title: '生成草稿',
    text: '调用 POST /api/eval/cases/draft 生成脱敏 Eval Case 草稿；失败会显示后端错误并可重试，不会泄露原始 trace/evidence。'
  },
  'draft.save': {
    title: '保存为评测用例',
    text: '调用 POST /api/eval/cases 将完整 case 保存到目标 suite（含来源元数据）；成功后套件列表即时合并该自定义用例。'
  },

  // ---------- B2: canary ----------
  'canary.button': {
    title: 'Canary 巡检',
    text: 'Synthetic Canary：定时/手动运行指定套件并记录事件与告警；点击查看状态、最近事件或手动触发。'
  },
  'canary.enabled': {
    title: 'Canary 启用状态',
    text: '后端 uct8086.ai.eval.canary.enabled 开关（默认 false）；关闭时定时调度不运行，仍可查看历史事件，且手动触发接口不受 enabled 限制。'
  },
  'canary.cron': {
    title: 'cron 定时表达式',
    text: 'Spring 定时表达式（如 0 0 */6 * * *），决定自动巡检频率。'
  },
  'canary.suiteId': {
    title: 'canary 套件',
    text: 'Canary 巡检使用的套件 id（默认 smoke-compliance），可包含合并后的自定义用例。'
  },
  'canary.epochs': {
    title: 'canary epochs',
    text: '每次 Canary 运行每个 case 重复执行的次数。'
  },
  'canary.webhookConfigured': {
    title: 'Webhook 配置',
    text: '是否配置了告警 webhook URL；未配置时告警事件 webhookStatus=DISABLED。'
  },
  'canary.alertFormat': {
    title: 'alertFormat 告警格式',
    text: 'Webhook 告警负载格式（由后端配置决定，如 generic/feishu/dingtalk 等）。'
  },
  'canary.cooldown': {
    title: '告警冷却 alertCooldownSeconds',
    text: '两次 webhook 告警之间的最小间隔秒数（按 suite 维度，默认 1800，0 关闭冷却）；仅当存在告警原因时检查，冷却期内跳过发送并记 COOLDOWN，SENT/FAILED 锚定冷却而 DISABLED/COOLDOWN/NOT_NEEDED 不续期。'
  },
  'canary.running': {
    title: 'running 运行中',
    text: '是否有 Canary 触发流程正在进行；并发手动触发会返回 409 conflict。'
  },
  'canary.currentRunId': {
    title: 'currentRunId',
    text: '当前进行中的 Canary 运行 id（无则为空）；为单实例内存状态，重启后运行中标记会丢失，但旧 run 仍在 DB 继续执行。'
  },
  'canary.lastEvent': {
    title: 'lastEvent 最近事件',
    text: '最近一条 Canary 事件摘要（时间/触发方式/gate/告警/webhook）。'
  },
  'canary.trigger': {
    title: '立即运行 Canary',
    text: '手动触发一次 Canary 巡检（triggeredBy=MANUAL，不受 enabled 限制，使用评测账号执行）；会调用 LLM 产生费用，返回 run 摘要并异步监控，单实例并发触发返回 409。'
  },
  'canary.triggeredBy': {
    title: 'triggeredBy 触发方式',
    text: 'SCHEDULE（定时）或 MANUAL（手动触发）。'
  },
  'canary.alertTriggered': {
    title: 'alertTriggered 告警触发',
    text: '本次事件是否满足告警条件（监控超时、run FAILED/CANCELLED、门禁失败、基线回归、监控异常，按后端开关）；无告警原因时 webhookStatus=NOT_NEEDED 且不占冷却。'
  },
  'canary.alertReasons': {
    title: 'alertReasons 告警原因',
    text: '触发告警的原因列表（如 canary_timeout、run_FAILED/run_CANCELLED、门禁 reasons 或 gate_failed、基线 regressions 或 baseline_regression、monitor_error）；悬停查看完整原因。'
  },
  'canary.webhookStatus': {
    title: 'webhookStatus',
    text: 'Webhook 发送结果：SENT（成功）/ FAILED（失败）/ DISABLED（未配置）/ COOLDOWN（冷却中跳过）/ NOT_NEEDED（未触发告警，无需发送）。'
  },
  'canary.webhookStatus.SENT': { title: 'SENT', text: 'Webhook 告警发送成功（2xx）。' },
  'canary.webhookStatus.FAILED': { title: 'FAILED', text: 'Webhook 发送失败（非 2xx/超时/异常），错误信息见 webhookError。' },
  'canary.webhookStatus.DISABLED': { title: 'DISABLED', text: '未配置 Webhook URL，告警未发送。' },
  'canary.webhookStatus.COOLDOWN': { title: 'COOLDOWN', text: '处于告警冷却期，本次跳过 webhook 发送。' },
  'canary.webhookStatus.NOT_NEEDED': { title: 'NOT_NEEDED', text: '本次未触发告警，无需发送 webhook。' },
  'canary.webhookError': {
    title: 'webhookError',
    text: 'Webhook 发送失败时的错误摘要（已截断且 URL 已脱敏）。'
  },
  'canary.passAt1': { title: 'canary pass@1', text: '该次 Canary 运行（COMPLETED 时）的 pass@1 指标。' },
  'canary.gatePassed': { title: 'canary gate', text: '该次 Canary 运行的门禁结论（PASS/FAIL/待定）。' },
  'canary.runId': { title: 'runId', text: 'Canary 事件关联的运行 id；点击可打开运行详情。' },
  'canary.time': { title: '事件时间', text: 'Canary 事件记录创建时间。' },
  'canary.openRun': { title: '打开运行详情', text: '关闭 Canary 弹窗并跳转到该运行的详情页。' },
  'canary.baseline': {
    title: 'Canary 与基线',
    text: 'Canary 运行与普通运行使用同一基线规则：仅选择同套件 COMPLETED 运行（或 run.baselineRunId）；告警口径由 Canary 事件与门禁/阈值决定。'
  },

  // ---------- P2-B: judge human review & calibration ----------
  'trialDrawer.review': {
    title: '人工复核 Judge Review',
    text: '评测用户对 trial 的人工判定（通过/不通过 + 可选评分/备注）；单 trial 仅保留一条复核，后写覆盖并更新 reviewer 与 judge 快照（不保留历史版本）。'
  },
  'trialDrawer.review.humanPass': {
    title: '人工判定 humanPass',
    text: '人工对 trial 是否通过的判定（必填）：true=通过 / false=不通过；用于与 judge 判定计算一致率与 Cohen\'s kappa。'
  },
  'trialDrawer.review.humanScore': {
    title: '人工评分 humanScore（可选）',
    text: '可选的人工质量分，范围 0..1（保留 4 位小数）；留空保存为空，不参与一致率/混淆矩阵计算。'
  },
  'trialDrawer.review.note': {
    title: '复核备注 note（可选）',
    text: '可选备注（最多 1000 字符）；保存时规范化换行并去除控制字符，留空保存为 null。'
  },
  'trialDrawer.review.judgeSnapshot': {
    title: 'judge 判定快照',
    text: '保存复核时从 trial scores 提取的 judge 结果快照：优先单个 llm-judge/judge-v1 的 PASS/FAIL；无 judge 或 judge ERROR/SKIP 时回退 trial 的 SCORED_PASS/SCORED_FAIL（judgeSource 标明口径）；多 judge 冲突也回退整体判定。非 PASS/FAIL verdict 不产生可判定 judge 标签。'
  },
  'trialDrawer.review.agrees': {
    title: '与 judge 是否一致',
    text: '人工判定与 judge 快照的 PASS/FAIL 是否一致；任一方不可判定（如 LIMIT/UNSCORED 或 judge ERROR）时为“不可判定”，不计入一致率分母。'
  },
  'trialDrawer.review.reviewer': {
    title: '复核人 / 时间',
    text: '最近一次保存复核的评测用户与时间（createdAt 首次复核，updatedAt 最近更新）。'
  },
  'trialDrawer.review.delete': {
    title: '删除人工复核',
    text: '删除当前 trial 的唯一复核记录（需要二次确认）；不会删除 trial 或 judge 评分，删除后该 trial 回到未复核状态。'
  },
  'calibration.panel': {
    title: 'Judge 校准摘要',
    text: '基于当前运行（runId）的 trial 与人工复核实时计算：reviewedCount、coverage、混淆矩阵、agreementRate 与 Cohen\'s kappa；只统计 SCORED_PASS/SCORED_FAIL 且人工/judge 双方可判定的样本。'
  },
  'calibration.reviewedCount': {
    title: 'reviewedCount 已复核',
    text: '该 run 中存在人工复核记录的 trial 数（含非 SCORED_PASS/SCORED_FAIL 的 trial）。'
  },
  'calibration.coverage': {
    title: 'coverage 复核覆盖率',
    text: 'reviewedScoredCount / totalScoredTrials（仅 SCORED_PASS/SCORED_FAIL 的可校准 trial）；分母为 0 时为 null。'
  },
  'calibration.agreementRate': {
    title: 'agreementRate 一致率',
    text: '(TP + TN) / decisiveReviewedCount，只统计人工与可判定 judge 标签都存在的样本；分母为 0 时为 null。'
  },
  'calibration.cohenKappa': {
    title: 'Cohen\'s kappa',
    text: '二分类 PASS/FAIL 的 Cohen kappa（正类=PASS）：(po − pe)/(1 − pe)；样本为 0 或单类别退化（pe=1，分母为 0）时为 null（不可判定，不伪造 0）。小样本/类别不均衡时 kappa 不稳定，需结合混淆矩阵与样本量解读。'
  },
  'calibration.confusionMatrix': {
    title: '混淆矩阵（human vs judge）',
    text: '正类=PASS，actual=humanPass，predicted=judgePass。TP=humanPass&judgePass；TN=humanFail&judgeFail；FP=humanFail&judgePass（judge 误判通过）；FN=humanPass&judgeFail（judge 误判失败）。'
  },
  'calibration.unreviewed': {
    title: 'unreviewed 未复核',
    text: '尚未人工复核的 trial 数（unreviewedCount 全部 trial，unreviewedScoredCount 仅可校准 trial）；excludedFromAgreementCount 为已复核但无可判定 judge 标签的样本。'
  },
  'calibration.judgeSourceCounts': {
    title: 'judgeSourceCounts 口径分布',
    text: '一致率分母中各 judge 标签来源计数：llm-judge 为真实 judge 结果，trial-verdict-fallback / trial-verdict-multi-judge 为回退到整体 SCORED_PASS/FAIL 的样本（用于透明标注口径）。'
  },
  'calibration.slices': {
    title: '按 category / risk 切片',
    text: '按 trial evidence 中 case 的 category / risk 分组计算相同校准指标；缺失时归入 uncategorized / unspecified。'
  },
  'calibration.empty': {
    title: '暂无校准数据',
    text: '当前运行没有可校准的 trial 或尚未人工复核；打开 Trial 抽屉完成人工复核后会自动刷新校准摘要。'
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
