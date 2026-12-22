# 本地真实模型启动（必须按历史方式）

本机真实模型回归/复测必须按下述历史方式启动。**禁止用 IDEA 默认 run config、应用默认库、脚本默认库、临时库或替代端口**；启动后必须核查日志和健康检查，不能只看端口。以下 `<REPO>`、`<IDEA_MAVEN>` 和 `<RUNTIME_LOG_DIR>` 分别表示仓库绝对路径、IDEA 自带 Maven 可执行文件和仓外运行日志目录，使用时替换为本机值，不得把本机密钥或用户路径写入仓库。

## 环境与密钥注入

- 真实模型环境由 `scripts/local/start-backend.sh` 内部 `source scripts/local/model.env` 注入。`scripts/local/` 已在 `.gitignore`；`model.env` 由本机维护，**禁止直接读取、打印、复制或提交其内容**，启动脚本正常加载不属于直接读取。
- AI provider 固定使用 `ENV` 模式，禁止从数据库读取 provider 密钥配置，`keyRef` 必须为 `ENV`，禁止 `keyRef=DB`。若本地 htax 库中的 provider 被保存为 `DB`，启动前必须先恢复为 `ENV`，再使用已有 `AI_API_KEY`；不得通过补充其他密钥配置维持 DB 模式。
- 必要环境变量名（只记录名称，不记录值）：`AI_API_KEY`（兼容 `DEEPSEEK_API_KEY`）、`AI_BASE_URL`、`AI_MODEL`。
- htax 库已有 provider（strict seed 跳过）时，provider/model 名称以库中业务配置为准，密钥只从 `ENV` 读取；日志必须确认实际加载的是 `deepseek` / `deepseek-flash`，健康检查中的 `keyRef` 必须为 `ENV`。
- Redis 固定使用 `127.0.0.1:6379`，健康检查 `redis.available` 必须为 `true`。

## 构建前置

启动脚本使用 `backend/target/config-mgr.jar`，不是 IDEA 的 classes。若 jar 不是当前 HEAD 构建的，先在仓库根目录执行：

```bash
cd backend
"<IDEA_MAVEN>" -o -q -s maven-settings.xml -DskipTests package
```

禁止 `clean`。

## 后端（历史命令）

在仓库根目录执行，必须显式设置 `PREVIEW_DB_URL` 并作为后台任务运行：

```bash
PREVIEW_DB_URL="jdbc:h2:file:./data/config_mgr_db_htax_20261203_0021_v1;DB_CLOSE_DELAY=-1" \
  bash scripts/local/start-backend.sh > "<RUNTIME_LOG_DIR>/backend-final-regression.log" 2>&1
```

- 脚本进入 `backend/` 后启动 `config-mgr.jar`，参数为 `--server.port=8081 --spring.datasource.url=$PREVIEW_DB_URL --app.ai.memory.min-messages=30 --app.file.storage-path="$repo_root/backend/data/files"`（仓库绝对路径，满足所有部署统一绝对路径校验）。
- 端口固定 **8081**；数据库固定 `backend/data/config_mgr_db_htax_20261203_0021_v1.mv.db`。脚本缺省 `config_mgr_db_local` 不是本次真实回归库。
- **禁止**不设置 `PREVIEW_DB_URL`、使用应用默认 `config_mgr_db`、新建临时库、使用其他端口、用 IDEA 默认 run config 或 `spring-boot:run` 代替。
- 若 IDEA 后端占用 8081，必须先关闭；启动脚本只会清理命令行含 `config-mgr.jar` 的对应进程。

## 前端（历史命令）

在仓库根目录执行并作为后台任务运行：

```bash
bash scripts/local/start-frontend.sh > "<RUNTIME_LOG_DIR>/frontend-final-regression.log" 2>&1
```

端口固定 **5202**，`/api` 代理到 `http://localhost:8081`。仅脚本不可用时才可在 `frontend/` 使用等价命令 `npm run dev -- --host 0.0.0.0 --port 5202`。

## 启动后必须核查

1. 后端日志必须出现默认 profile、`Tomcat started on port 8081`、指定 htax JDBC URL、Flyway 校验成功、`Started ConfigMgrApplication` 和 `AI provider runtime assembled provider=deepseek model=deepseek-flash`；不得出现 `FlywayException`、Schema-validation 失败、`AI_KEY_MISSING` 或 `Connection refused`。
2. 健康检查：

```bash
curl -fsS http://127.0.0.1:8081/api/ai/health
curl -fsS -o /dev/null -w '%{http_code}\n' http://127.0.0.1:5202/
curl -fsS -o /dev/null -w '%{http_code}\n' http://127.0.0.1:5202/api/ai/tools
```

期望 `available:true`、`code:AI_AVAILABLE`、`model:deepseek-flash`、`redis.available:true`、provider `keyRef=ENV`，前端及代理均为 200。
3. 前端日志必须出现 `VITE ... ready` 和 `Local: http://localhost:5202/`。新启动应使用新的仓外日志名，避免覆盖需要保留的历史证据。

以上只是启动规范；任何一次启动、健康和真实模型调用是否通过，必须以当次日志和接口结果为证据。
