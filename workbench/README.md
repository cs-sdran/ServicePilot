# ServicePilot 管理工作台

按根 README 准备演示环境。已有 infra/.env 时保留原文件，在仓库根执行以下命令。

```powershell
docker compose --env-file infra/.env -f infra/compose.yaml up -d --build
```

默认访问 http://127.0.0.1:8088 ，填写本机配置的演示访问码。仅适合本机演示，共享访问码可切换演示客户、售后和主管。不要开放到公网。新建环境先按根 README 生成密钥和访问码。

## 页面与数据来源

| 哈希路由 | 功能及边界 |
| --- | --- |
| #/consult | 咨询气泡、快捷问题、补充资料、维修确认、退款进度。本次登录的输入保存在内存，业务结果由 Java 轮询返回。 |
| #/repairs | 售后查看工单、设备、处理历史并推进状态。 |
| #/refunds | 主管核对整条订单项、填写理由并审批，无支付。 |
| #/events | 按事件序号绘制已加载节点与瀑布，起点由 occurredAt 减 durationMs 估算。可加载更多，无法还原未上报的内部 span。 |
| #/dashboard | 上海时间近 7 天的客户样本。工单量、等待审批至恢复、意图、终态成功占比、Token 估算、平均节点累计耗时。模拟图表单独切换。 |
| #/products | 在售商品、新增、编辑及停用。停用后不在在售列表中。 |
| #/orders | 客户订单、商品明细及签收情况，支持售后录入单个 SKU 和数量。 |
| #/customers | 当前授权客户姓名与状态，目录管理员可按完整编号查询或建档。查目录不切换授权。 |
| #/warranty | 模拟维护型号、保修月数、版本与生效日期。 |
| #/policies | 模拟维护退款天数、版本和生效日期。 |
| #/knowledge | 模拟维护分类、型号、标题和正文，不触发索引。 |

六个管理页面的模拟区支持校验、筛选、分页、增删改和状态切换，刷新或退出即清空。Java 数据与模拟数据隔离，接口报错不自动切模拟。商品和订单按游标最多读取前 200 条，本地分页。真实订单修改删除、客户全量列表和物理删除等缺口见 src/catalog.ts。不要通过模拟区判断 Java 政策是否生效。

商品写入和全局建档分别由 Java 的 SERVICEPILOT_SECURITY_CATALOG_WRITER_IDS 和 SERVICEPILOT_SECURITY_DIRECTORY_ADMIN_IDS 控制，Compose 默认均为空。仅在隔离演示环境按需给 7201 单独授权。Java 本地联调需启用对应 profile 并设置 SERVICEPILOT_JAVA_TRACE_FILE 为可写文件，Compose 使用 /dev/null 激活 SDK 且不留存导出文件。

## 代码与验证

- main.ts 注册组件、路由和 Pinia。router.ts 守卫页面，state.ts 管会话。api.js 按角色取凭证，同一写入超时重试复用键。server.mjs 按路径与方法代理，Java 负责最终鉴权。
- 默认不开 SSE。Java 实现同源任务 stream 且网关显式放行后，构建时设置 VITE_TASK_SSE=1。stream.ts 只接收 JSON delta 文本，不更新业务状态。
- metrics.ts 仅对有 tokenUsage 的事件按输入与输出每百万单价估算。未上报或未定价显示缺失，不能当作零成本。
- Node 24 下在 workbench 执行 npm ci、npm run build、npm test。运行 npm run test:e2e 前启动整套服务，配置 SERVICEPILOT_DEMO_ACCESS_CODE、SERVICEPILOT_UI_BASE_URL 和 Chromium。原用例会真实创建演示工单和审批，复跑用 SERVICEPILOT_UI_REFUND_MESSAGE 指定另一条符合期限且未审批的演示订单项。
