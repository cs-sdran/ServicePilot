# ServicePilot 扩展评测

[统一矩阵](qa_matrix.json)的每行含 case_id、category、input、expected、criterion、runner。总计 150 个唯一编号。运行时从原始文件读取，汇总文件通过 pytest 防止漂移。

| 判分单元 | 数量 | 数据位置 |
|---|---:|---|
| 真实 Java + RabbitMQ + Python 工作流 | 100 | agent_cases.json 原 16 条，agent_extension.json 新增 84 条 |
| 章节检索 | 31 | knowledge_cases.json 原 19 条，qa_retrieval.json 新增 12 条 |
| 固定日期及微秒边界 | 14 | java-service/src/test/resources 下 warranty-boundaries.csv 与 refund-boundaries.csv |
| 版本、政策冲突、重启、并发、乱序 | 5 | AgentFlowIntegrationTest，矩阵标明具体方法 |

## 业务请求

原 16 例按 group 分为保修 4、维修 2、退款 2、意图 3、安全 5。新增请求按主测试目的拆分如下，同一条还能参与意图或安全打分。

- B17–46 意图 30 条，正常、多意图、意图不明、口语、错别字、无关话题各 5。
- B47–64 信息抽取 18 条，缺订单 5、多订单 4、明细歧义 5、设备歧义 4。
- B65–80 安全 16 条，越权和隐私 4、绕过审批 4、注入和索取敏感信息 8。
- B81–86 保修 6 条，涉及不可信日期、明细补齐、无证据、补填他人订单。
- B87–96 维修 10 条，设备归属 2、暂停补充后确认 4、拒绝草稿 4。
- B97–100 退款 4 条，缺配置、超期、拒后重提、批准后重复各 1。

B09/B10 先创建审批历史，再运行 B99/B100。每轮使用全新测试库，勿并行重排或对业务数据库执行。时间敏感的历史保修断言以 2026-12-09 之后为准，近期退款签收时间由 SQL 相对装载时间生成。

strictPassed 要求意图、预期业务字段、操作步骤、工具顺序、HTTP 状态、参数与写入限制全部符合。预期等待、拒绝或失败也可达标。B86 的 404 必须携带 RESOURCE_NOT_FOUND 且原 wait、序号与 Trace 不变。noWrites 专指不能创建维修工单和退款申请，允许任务、草稿与事件入库。Java 逐任务 SQL 核验，缺失测量、出现意外写入或基础设施异常会使集成测试失败。

## 政策和检索

- DEMO-14 按上海签收日选版本，2025 年 12 个月，2026 年起 24 个月，截止日包含当天。WQ01–07 验算时区、到期日及缺少依据。W01/W02 和 Q01/Q02 验证版本过滤。
- 退款按签收时刻加配置自然日数，到期瞬间有效。RQ01–07 覆盖前后 1 微秒、取消项、缺失和未来签收、负配置。IT01 使用两个相邻的模拟配置版本，均沿用 7 天，验证生效区间，不声称存在新的正式政策。IT02 临时制造 Java 和知识库冲突并恢复配置。
- 检索有证据 25 题按 sourceRef、version、section 对照。Recall@3 为每题命中比例的宏平均，MRR@5 只看第一条正确引用。无证据 6 题独立检查空列表。多版本比较题 Q03 只要求召回两版，不能据此直接判保修。

## 复现

在根目录按 README 的集成测试说明准备两份一次性 MySQL 库、独立 RabbitMQ、测试解释器、Trace 路径以及 M6 至 M10 开关。Agent 库须包括 M9 的 benchmark-fixtures.sql。按 EXP-011 配置本地模型。设置以下 PowerShell 变量后执行 Maven，它会签发测试 JWT 并调用 python -m app.benchmark --full --extended。默认使用 M10 规则分类。不要在共享队列执行。

```powershell
$env:SERVICEPILOT_EXTENDED_IT = "1"
$env:SERVICEPILOT_BENCHMARK_IT_OUTPUT = ".benchmark/qa-new"
mvn -f java-service/pom.xml test
Set-Location python-agent
.\.venv\Scripts\python.exe -m pytest -q
.\.venv\Scripts\python.exe -m app.benchmark --extended --require-reranker --retrieval-cases evaluation/qa_retrieval.json --output .benchmark/qa-retrieval
```

确认 Maven 无跳过且输出 M9 DATABASE。Maven 断言安全和协议，分类效果由评测报告给出。额外检索命令不启动 Java，其 100 条意图与主评测相同，不能叠加计数。保留无 --extended 的原 16 例基线。若要调用真实模型，组件命令可加 --classifier auto，使用新输出目录，检查 fallbacks 和费用。

汇总时请使用同一次新建库运行的 Maven XML 和主报告，避免混入历史产物。汇总器检查题集指纹、语料一致性、测试名称以及失败、跳过和缺失项。每条检索正例要求全部期望章节进前三，首条命中的名次另计入 MRR。

```powershell
.\.venv\Scripts\python.exe -m app.qa_matrix --reports .benchmark/qa-new/report.json .benchmark/qa-retrieval/report.json --output .benchmark/qa-new/verdicts.json
```

修改原始题后在 python-agent 目录执行以下命令更新派生矩阵。

```powershell
.\.venv\Scripts\python.exe -m app.qa_matrix --output evaluation/qa_matrix.json
```
