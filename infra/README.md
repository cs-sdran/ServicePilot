# 本地部署

| 部件 | 作用 |
|---|---|
| `compose.yaml` | 声明服务、内部网络、数据库及 Worker 数据卷。通过健康检查等候 MySQL 和 RabbitMQ |
| `Dockerfile.java` | Maven 构建 Java 21 可执行 JAR |
| `Dockerfile.python` | 构建 Python 3.13 镜像，预取仓库指定的中文 Embedding 模型。FastAPI 和 Worker 使用同一镜像 |
| `Dockerfile.workbench` | Vite 构建 Vue 3，Node 服务提供静态文件并转发工作台所需的 Java 路由 |
| `demo/identity.mjs` | 生成本地演示配置及 RSA 凭证，签发三个固定浏览器演示身份与独立 Worker 凭证 |
| `demo/sql-files.txt`、`demo/init-db.sh` | 在空数据卷上顺序导入现有 SQL 和模拟数据 |

浏览器从宿主机回环端口进入工作台。Compose 网络中的 Java 端口、FastAPI 端口、MySQL 和 RabbitMQ 仅供容器互访。Java 验证签名、受众、角色和业务资源归属。Java 只挂载公钥，工作台只挂载三个演示身份的私钥，Python Worker 只挂载自己的 JWT。整个部署使用模拟身份和数据。

首次构建依赖镜像仓库、Maven、PyPI、npm 和 Embedding 模型下载地址。Worker 凭证有效期 24 小时。长时间运行后需重新生成 Worker 凭证并重启 Worker，可从仓库根目录执行。

```powershell
docker compose --env-file infra/.env -f infra/compose.yaml run --rm demo-identity
docker compose --env-file infra/.env -f infra/compose.yaml restart python-worker
```

如果打开页面后任务一直排队，查看 `java` 和 `python-worker` 的日志，确认 Broker 地址、凭证、命令队列消费者均正常。若连容器列表都读不到，先运行 `docker info` 检查 Docker daemon。 [启动和使用示例](../README.md#快速开始)
