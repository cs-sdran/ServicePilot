# ServicePilot

![版本 1.0.0](https://img.shields.io/badge/ServicePilot-1.0.0-blue)
![Java 21](https://img.shields.io/badge/Java-21-orange)
![Python 3.13](https://img.shields.io/badge/Python-3.13-blue)

ServicePilot 帮助电脑及数码产品的售后团队在一个工作台查保修、建维修单和审批退款。

## 快速开始

需要 **Node.js 24**、已启动的 **Docker Desktop 或 Docker Engine** 和 **Docker Compose V2**，使用 Linux 容器。容器内提供 Java 21 和 Python 3.13。本地演示已内置模拟订单和知识库，无需模型 API 密钥。

**Windows PowerShell** · 在仓库根目录执行

```powershell
node infra/demo/identity.mjs init-env
powershell.exe -NoProfile -ExecutionPolicy RemoteSigned -File .\infra\demo\build-windows.ps1
docker compose --env-file infra/.env -f infra/compose.yaml ps
```

**macOS / Linux** · 在仓库根目录执行

```bash
node infra/demo/identity.mjs init-env
docker compose --env-file infra/.env -f infra/compose.yaml up -d --build
docker compose --env-file infra/.env -f infra/compose.yaml ps
```

打开 [127.0.0.1:8088](http://127.0.0.1:8088)，使用 `infra/.env` 中的 `SERVICEPILOT_DEMO_ACCESS_CODE` 登录。初始化命令会保留已有配置。首次构建会下载镜像、依赖和中文 Embedding 模型，可能超过 5 分钟。

## 使用示例

进入 **客户咨询**，粘贴以下文字，点击 **提交咨询**。

```text
查询 SP2025120901 订单项4201的保修
```

页面显示保修到期日 `2026-12-09` 和政策依据 `mock-policy/w-demo14/v1 v1`。例如，2026-12-17 查询时显示「已过保」。状态按服务端的上海业务日期计算。点击 **查看执行记录** 可查看本次任务的 Trace ID 和节点耗时。

## 工作台实拍

以下界面截取自本地运行的 ServicePilot，使用演示订单和客户数据。

### 客户咨询与保修结论

![客户咨询界面，展示保修结论、到期日和引用的政策](workbench/screenshots/warranty.png)

### 维修草稿与客户确认

![维修草稿界面，展示设备序列号、故障分析、证据引用和确认建单按钮](workbench/screenshots/repair-confirmation.png)

<details>
<summary>Agent 执行记录与 Trace 瀑布图</summary>

![执行记录界面，展示保修任务的节点顺序、耗时与事件状态](workbench/screenshots/trace.png)

</details>

<details>
<summary>订单管理与数据看板</summary>

![订单管理界面，展示通过 Java 接口加载的演示订单、筛选栏和查看明细入口](workbench/screenshots/orders.png)

![数据看板界面，展示近期演示工单趋势、意图分布和执行指标](workbench/screenshots/dashboard.png)

</details>

## 功能

- **规则与证据** · Java 按订单项计算保修和退款资格，Agent 检索并引用政策，证据缺失时明确提示。
- **人工确认** · 客户核对设备、故障和建议后确认建单，主管审批退款后 Agent 恢复执行。演示只记录退款审批结果。
- **可靠写入** · 审批结果和 Outbox 同事务提交，经 RabbitMQ 触发恢复。幂等键约束重复写入。
- **执行可追踪** · Vue 工作台查看任务时间线和节点耗时，仓库提供测试和评测脚本。

## 配置

本地演示配置位于 `infra/.env`。访问码及数据库、消息队列密码由初始化脚本随机生成。

| 参数名 | 默认值 | 说明 |
| --- | --- | --- |
| `SERVICEPILOT_DEMO_PORT` | `8088` | 工作台监听的本机端口，冲突时可修改 |
| `SERVICEPILOT_DEMO_ACCESS_CODE` | 随机生成 | 演示工作台登录访问码 |
| `SERVICEPILOT_DEMO_DB_ROOT_PASSWORD` | 随机生成 | 演示 MySQL 管理员密码 |
| `SERVICEPILOT_DEMO_DB_PASSWORD` | 随机生成 | Java 使用的 MySQL 应用账号密码 |
| `SERVICEPILOT_DEMO_MQ_PASSWORD` | 随机生成 | Java 和 Worker 使用的 RabbitMQ 密码 |
| `SERVICEPILOT_SECURITY_CATALOG_WRITER_IDS` | 空 | 允许修改共享商品的售后员工 ID |
| `SERVICEPILOT_SECURITY_DIRECTORY_ADMIN_IDS` | 空 | 允许查询全局客户目录和建档的售后员工 ID |
