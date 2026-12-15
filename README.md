# StaffOS DataAgent

StaffOS 商业智能子产品 1.41，产品键 `analytics`。支持[智能报告与订阅](docs/analytics/reports.md)、[项目空间与作品协作](docs/analytics/spaces.md)、[仪表板与自助分析](docs/analytics/boards.md)、[多轮智能问数](docs/analytics/dialog.md)、[指标中心与通用查询](docs/analytics/metrics.md)、[数据中心与独立元数据库](docs/analytics/data-center.md)。数据中心支持 [Excel、CSV 预检与按列导入](docs/analytics/data-center.md#文件导入预检)，以及 MySQL、PostgreSQL、Hive、ClickHouse 只读视图。默认 Compose 只在本机提供 H2 演示。

从「数据接入与建模」进入[数据连接巡检、可视化关联和字段血缘](docs/analytics/data-center.md#数据连接巡检与字段同步)。支持外部 PostgreSQL 和 MySQL 的只读连接池、字段变化确认、个人快照的日期窗口增量刷新、[跨源执行诊断](docs/analytics/data-center.md#执行诊断与跨源读取)，以及[全量质量试跑、异常批次拦截与修复重跑](docs/analytics/data-center.md#全量质量试跑与异常批次处理)。

左侧按[六个业务模块](docs/analytics/workflow.md)组织。数据连接可批量巡检，数据模型可清洗合并、创建[逐行计算字段](docs/analytics/data-center.md#逐行计算字段)、配置[固定筛选](docs/analytics/data-center.md#模型固定筛选)、[更换来源并对账](docs/analytics/data-center.md#迁移单张来源表)、比较和恢复历史版本，后台调度支持 [StaffOS 授权复核和告警确认](docs/analytics/operations.md#后台调度授权)，指标中心支持[组合筛选与对账](docs/analytics/metrics.md#原子指标组合筛选)、[口径诊断、判重与发布前试算](docs/analytics/metrics.md#口径诊断与复用)、[版本保留和故障隔离](docs/analytics/metrics.md#指标版本保留与隔离)及[我的作品升级](docs/analytics/metrics.md#我的作品升级)。智能问数可[检查范围并区分拒绝和澄清](docs/analytics/dialog.md#区分拒绝和澄清)。问数、分析、看板和报告可[核对源数据](docs/analytics/workflow.md#核对源数据)。

[数据权限、变更预览与历史](docs/analytics/permissions.md) · **[按分析流程使用](docs/analytics/workflow.md)** · **[离线部署与运行管理](docs/analytics/operations.md)** · [账本连接与批次复核](docs/analytics/operations.md#账本连接与批次复核) · [上传库备份与隔离恢复](docs/analytics/operations.md#上传库和元数据库同批备份) · **[打开接入指南](docs/analytics/integration.md)** · [实际运行清单](src/main/resources/META-INF/platform-manifest.yaml) · [授权示例](deploy/policy.example.json) · [隔离验收](tests/integration.py) · [1.0 测试报告](docs/analytics/validation-1.0.md)

[实现方案](docs/analytics/README.md) · [分析任务设计](docs/analytics/analysis-task.md) · **[本次实现和验收](docs/analytics/analysis-implementation.md)** · [数据连接与数据模型计划](docs/analytics/connections-modeling-plan.md) · [十个平台对比](docs/analytics/benchmark.md) · [工程设计](docs/analytics/engineering.md) · [Quick BI 调研](docs/analytics/research.md)

按分析流程使用 [跨源关联](docs/analytics/data-center.md#跨源关联)、[智能语义](docs/analytics/metrics.md#智能语义)、[自由画布](docs/analytics/boards.md#自由画布) 和[业务归因](docs/analytics/attribution.md)。多表建模可先发现关联，再按个人权限物化。通过[业务知识与反馈学习](docs/analytics/dialog.md)维护术语，在指标中心编排公式树并进入深度分析逐层核对贡献。每个功能的支持范围、操作权限与验收方式见对应指南。

## 先看效果

当前源码在 1.3 基础上增加了按任务组织的工作台。构建后，在「深度分析」输入“上周销售额是多少”，选择扣除退款的净销售额，再下钻华东、点「只看线上」。回到第一步看华北，原来的华东分支仍可打开。用「继续分析」重算最近步骤，在「作品」找已保存的路径和看板。没有合适的数据时，到「待办」提交用途。入口由当前许可和数据范围决定。

以下门户说明对应已有部署。新工作台需要重新构建并同步接入清单。

使用 StaffOS 登录后，点击「DataAgent 智能分析」。门户实例使用标有“验收样本”的独立 PostgreSQL 数据和 Qwen3。请勿在问题中输入敏感信息。首页按权限提供分组贡献、净额拆解、交叉分析和个人分析路径。可把多步分析组合成仪表板，或带条件追问、生成报告和配置周期提醒。以下周报步骤需先点击左侧「销售周报」。

当前工作目录存在本地构建产物时，Windows 双击 `start-demo.cmd`。本机使用 Ubuntu-24.04 中的 Docker Engine，请保留显示日志的窗口，看到容器 healthy 后用浏览器打开 [销售周报](http://127.0.0.1:21120/)。未启动 Docker 的主机需要先准备 Docker Engine 与 Compose。脚本检测到 Windows Docker CLI 时直接使用该 CLI，否则走 WSL。

1. 默认显示上周净销售额 80 万元，前一周 100 万元，下降 20%。可切换实收与退款。
2. 点击华东的条形或表格名称，查看该区域按渠道拆分的 35 万元。再问“只看线上”，净额为 25 万元。撤销一步恢复 35 万元。
3. 重置后输入“上周净销售额比前一周少多少，哪个区域影响最大？”或“退款金额按渠道拆分”。条件可以接着修改。默认规则模式仅支持模板规定的词语及其组合，无法识别时保留上次结果。
4. 查询“上周华北线上净额”应显示没有流水。没有记录与净额为零的情形分开呈现。

模拟业务日固定为 2026-12-14，数据区间为 11 月 30 日至 12 月 13 日。所有金额按分入库，按万元展示。只计成功事件，退款在实际入账周扣减。前期非正时不计算环比。图表和变化说明使用同一份查询结果。

## 从源码构建与部署

要求 JDK 17、Maven 3.6.3 或以上、Node.js 22 或 24、npm、Docker Compose。构建机先生成应用产物，Dockerfile 只打包运行时，减少容器对 Maven 和 npm 仓库的依赖。首次部署及代码变更后，在项目根目录执行以下命令。

```sh
npm --prefix web ci
npm --prefix web run build
mvn clean package
docker compose config --quiet
docker compose up -d --build --wait
docker compose ps
```

使用 Windows 构建、WSL 部署时，上面前三条命令在 PowerShell 执行，之后用 `./start-demo.cmd`。WSL 若在没有前台命令时自动停止，单独执行 `up -d` 无法维持服务，脚本会跟随日志以保持当前会话。另开 PowerShell 查看状态或停止本项目。

```powershell
wsl -d Ubuntu-24.04 -- docker compose ps
wsl -d Ubuntu-24.04 -- docker compose logs --tail 80
wsl -d Ubuntu-24.04 -- docker compose down
```

在 Linux 上直接执行 `docker compose down`。Compose 项目名为 staffos-dataagent，使用独立的 analysis 网络，不操作其他项目。没有持久化卷，重建后端或重启 JVM 会重建 H2 内存账本。镜像构建不要求共享 StaffOS 网络。

| 服务 | 构建输入 | 访问范围 |
| --- | --- | --- |
| analytics-web | Vue 3、TypeScript、ECharts 编译得到的 web/dist，Nginx 提供静态文件和反向代理 | 仅 127.0.0.1:21120 映射至容器 80 |
| analytics-api | Maven 输出 target/staffos-dataagent.jar，Java 17 字节码，默认容器 JRE 21 | 容器内 21120，无宿主机端口。Flyway 初始化 H2 模拟账本 |

可复制 `.env.example` 为 `.env`，按需调整 DATAAGENT_PORT、DEMO_REGIONS 和基础镜像。区域可以是华东、华北或两者的逗号分隔列表，留空拒绝查询。应用和 Nginx 运行镜像需提供 curl 以便健康检查。此机器的本地 .env 使用缓存的 Nginx 1.31.4 镜像摘要。私有配置不纳入 Git。

## 接口与边界

- 本机演示使用模拟租户 1，入口无认证，不向外开放。保留旧版 `POST /api/analytics/demo/query`，接入模式关闭此接口。
- 页面先读 `GET /api/analytics/catalog`，再按获准的动作调用 `POST /api/analytics/dashboards/sales/render`、`/api/analytics/queries` 或 `/api/analytics/questions`。所有查询复用后端公式和数据范围。点击周报下方“指标口径与别名”可查看可用指标和版本。
- 通过 [StaffOS 覆盖文件](deploy/staffos.yaml)启用接入模式。用户、租户和权限来自会话回查及服务端授权。支持 PostgreSQL 分析视图，未接入生产数据。网关需剥离两段前缀。请先在独立环境完成登录、数据权限和清单预演，再接入经批准的数据。
- 模型只输出候选计划。可先在模拟账本上使用 [模型覆盖文件](deploy/model.yaml) 和 [评测脚本](tests/model_eval.py)。未配置时使用规则，模型可用性和业务准确率需按实际端点确认。

## 回归与本地开发

```sh
mvn test
npm --prefix web run build
python docs/analytics/verify_sales.py
python tests/smoke.py http://127.0.0.1:21120/
python tests/model_eval.py --rules
python tests/integration.py
```

浏览器回归需要 Python Playwright 和 Chromium，使用默认双区域数据，截图输出至 target/desktop.png 和 target/mobile.png。独立运行后端时可用 `mvn spring-boot:run`，前端开发服务 `npm --prefix web run dev` 代理至 127.0.0.1:21120，先停用同端口的 Compose。

仅调试单包时，先构建 web/dist，再运行 `mvn -Pstandalone package`，然后执行 `python tests/smoke.py`。该模式使用临时端口并在测试后释放，独立产物位于 target/standalone，Compose 使用默认构建产物。

设计文件从 StaffOS Platform 迁入，底座代码引用固定在原仓库快照。现行设计以 docs/analytics 下的 Markdown 文件为准。
