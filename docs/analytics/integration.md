# StaffOS 接入指南 · 1.0

部署前先按[数据中心指南](data-center.md)准备独立元数据库和应用连接配置。

下方集成脚本使用隔离的模拟网关，用于可重复的回归测试。

本版提供一个可执行的销售主题。同一套查询会检查登录人能看哪些数据、问法对应哪个指标，以及金额能否回到账本。试点使用单实例服务，下文列出销售周报的四个基础接口。全部接口见[运行清单](../../src/main/resources/META-INF/platform-manifest.yaml)。后台任务、模型管理与离线部署见[运维手册](operations.md)。

| 入口 | 账本 | 认证 | 问数 |
| --- | --- | --- | --- |
| 默认 Compose | H2 冻结样本 | 本机演示 | 中文规则 |
| 叠加 [model.yaml](../../deploy/model.yaml) | 同一批 H2 样本 | 本机演示 | 通过兼容接口调用已配置模型 |
| 叠加 [staffos.yaml](../../deploy/staffos.yaml) | PostgreSQL 两张只读视图 | StaffOS 网关会话和 BI 授权文件 | 配置模型后启用，未配置时用规则 |

## 1. 在完全隔离的测试环境复现

完成[源码构建](../../README.md)后，在仓库根运行以下命令。需要 Python 3、Playwright 与 Chromium，Docker Compose 需支持 `!reset`。没有 Windows Docker CLI 时，集成测试使用 Ubuntu-24.04 的 Docker。WSL 需保持运行。

```sh
mvn test
npm --prefix web run build
mvn package
docker compose config --quiet
docker compose up -d --build --wait
python tests/smoke.py http://127.0.0.1:21120/
python tests/model_eval.py --rules
python tests/integration.py
```

[集成用例](../../tests/integration.py)创建独立 Compose 项目，用 PostgreSQL 16 运行跨租户、重复批次、跨周退款等合成流水，按上海时间将样本平移到最近两个完整自然周。临时账号只获三张测试视图的 SELECT。数据库及后端不发布端口，只有模拟网关绑定随机本机端口。测试结束释放临时容器、网络、口令及数据。不要将 [fixture.py](../../tests/fixture.py) 用于其他环境。

测试覆盖会话过期、身份冲突、强制改密、无产品、无入口、超管无数据授权、来源错误、查看者越权、隐藏指标、模型夹带额外字段、模型中断、执行中撤权、批次变化或不唯一、渠道追问、浏览器退出清屏。模拟用户仅获华东和净额权限，应见 35 万元，追问线上应见 25 万元。模拟服务用于检查请求格式和授权结果。切换到新的平台环境后应重新检查门户登录、问数效果和性能，并由业务人员确认口径。

## 2. 准备数据契约

接入前先用人工样本完成会话、数据范围和清单预演。只有 platform-iam 直连 StaffOS 底座库。数据团队将销售账本映射到独立 PostgreSQL 分析库，由部署方在连接参数中指定受控 schema。应用不接受 SQL、表名、连接地址、租户或授权列表作为请求参数。

| 视图 | 列与口径 |
| --- | --- |
| sales_batch_v | tenant_id bigint，batch_id text，start_day date，end_exclusive date，complete boolean。每个租户在目标区间应恰有一个已完成批次 |
| sales_event_v | tenant_id bigint，batch_id text，posted_day date，region text，channel text，kind text，amount_cents bigint，state text。一行一个去重后的入账事件 |

- 上游用租户、批次和事件编号去重，不能按金额去重。批次发布后不可修改，修订使用新批次号。整批覆盖最近两个完整的周一至周日，时间区间左闭右开。按 Asia/Shanghai 计算本周一作为结束日。任一日期缺数时 complete 应为 false。
- 只计 SUCCESS。PAY、REFUND 均为正整数分。退款按实际退款入账日扣减。完整批次的某组只有一期有流水时另一期按零计，两期都无流水时没有合计。空维度、其他事件类型和异常记录在发布前处理，维度值要与授权字典精确匹配。复算示例见 [verify_sales.py](verify_sales.py)。
- 应用账号只读两个视图。只授予指定库的连接、指定 schema 的使用和视图 SELECT 权限，限制建表、写表和底表读取。连接池上限 6，单条 SQL 超时 15 秒。Flyway 负责演示库与独立 BI 元数据库迁移。数据库应另行限制扫描成本。业务检查用 `GET /catalog` 和基准查询，`/healthz` 只检查进程。
- 从原报表抽样对账，先核对两期实收、退款和净额，再核对每个分组。不要用测试账本的 80 万元当真实业务基准。

## 3. StaffOS 统一登录和授权

以同级仓库 staffos-platform 的 74f4aef 为接口依据。网关通过门户登录，保留本人 `STAFFOS_SID`，清除外部身份头后注入 `X-Platform-Session-Id`、`X-Platform-User-Id` 和 `X-Platform-Tenant-Id`。后端只用该会话 Cookie 回查固定地址 `/auth/me`，不跟随重定向，不持有底座通用令牌。校验账号、产品、入口、功能码和身份一致性。POST 还需配置的精确 Origin、JSON 及 `X-Analytics-Request: 1`。网关到服务需有独立受限通道，本服务没有单独验证全局网关签名。

1. 预演[运行清单](../../src/main/resources/META-INF/platform-manifest.yaml)，核对 analytics 是否已占用及权限停用差异。[14 项清单](pilot-manifest.yaml)是远期设计，不能直接同步。当前运行清单使用容器 DNS 地址，网关需要能解析 analytics-web 和 analytics-api，前后端各剥离两段前缀。模板需要审批和实际租户分配。
2. 在隔离测试网络中准备网关和分析视图。网关能访问两个容器，允许 IAM 拉取内部清单，应用能访问受信网关、分析库和可选模型。示例编排不自动加入平台网络，不注册 Nacos，不发布宿主机端口。使用独立项目名，按隔离环境提供额外网络编排或受控 DNS。生产连接采用加密通道并校验证书。
3. 将 [环境示例](../../deploy/staffos.env.example)复制为根目录 `.env.staffos`。填入只读连接、账号、密码、网关内网地址和门户浏览器来源。后两者只写协议、主机和可选端口，不带尾斜线。不要把密码拼进 URL。根据需要添加模型配置。
4. 将 [授权样例](../../deploy/policy.example.json)复制为根目录 `.policy.json`，替换成试点账号。每个租户和用户组合只能有一条记录，重复则拒绝，未匹配时按数据中心的个人或主组织策略检查。该文件用于初始化管理人员的身份和销售数据范围，管理功能还要求对应的平台权限。普通读者通过数据中心授权，不应加入初始化文件。regions 先扣除 deniedRegions，剩余区域与 channels 同时限制行，用户筛选只能在其中缩小。每个维度 1 至 50 个候选值，每值最多 48 字符。dimensions 决定哪些维度可以分组或筛选，metrics 决定响应中的金额列。第一项指标和维度用于固定看板。净额由两项原始金额计算，授权 NET 并不会把其他金额返回给客户端。任意两项可推导第三项，敏感口径需整体评审。
5. 用下面的命令检查配置并启动隔离实例。若编排使用外部网络覆盖文件，在两条命令中都追加相同的 `-f` 参数。先在内部核对 `GET /.well-known/staffos-manifest.yaml` 返回正文。完成同名检查后再由平台管理员在隔离环境预演清单同步和角色审批，检查 `/workspace/analytics` 下的 `/apps/analytics/`。此过程不会由应用自动执行。

```sh
docker compose -p dataagent-pilot -f compose.yaml -f deploy/staffos.yaml config --quiet
docker compose -p dataagent-pilot -f compose.yaml -f deploy/staffos.yaml up -d --build --wait
```

配置文件只允许部署账户及相应容器用户读取。Java 容器运行身份为 10001。每次授权复核重新读取已挂载文件。若文件通过替换 inode 更新，须重建后端并确认容器读到了新版本。模型返回后和交付结果前都会复查权限。平台自身的权限缓存仍会影响撤权时效。浏览器在下一次请求发现登录失效后清除结果并通知同源门户。

## 4. 指标和查询接口

[指标定义](../../src/main/java/io/staffos/dataagent/SalesPlan.java)随代码发布，版本、别名、单位和计算方法在后端维护。sales@3 提供 NET v2 净销售额、PAID v1 实收、REFUND v1 退款。展示单位为万元，接口单位为分。计算公式改变时同步提升版本并复算基准。[指标中心](metrics.md)另有十个内置指标，并支持自定义指标编辑、复核、版本恢复和后台查询。跨表关联由上游授权视图维护。

| 网关统一前缀 /api/analytics | 额外功能权限 | 行为 |
| --- | --- | --- |
| GET /catalog | analytics:catalog:read | 获取允许的指标、别名、单位、维度、筛选值、问数方式、快照。工作台可传 workspace=true 省略快照，销售查询时仍须验证批次 |
| POST /dashboards/sales/render | analytics:dashboard:render | 仅允许 region、channel、snapshot，由服务端决定固定计划 |
| POST /queries | analytics:query:run | 按 plan 和 snapshot 执行 |
| POST /questions | analytics:query:run 及 analytics:chat:ask | 增加 question，在当前计划上追问 |

所有操作均需 analytics 产品、analytics:entry、目录权限、数据授权和至少一种查询或看板能力。每次读取重新鉴权。下方是首问示例。后续请求携带上次响应的完整 snapshot 和 plan，服务端独立确定批次和权限。snapshot.context 用于检测用户或权限变化，不赋予访问权。单实例重启后旧上下文失效，需刷新。

```json
{
  "plan": {"metric":"NET","groupBy":"REGION","region":null,"channel":null},
  "question":"上周净销售额按区域拆分"
}
```

成功返回 plan、metric、snapshot、rows 和 total。每行 previous 和 current 只含授权指标，delta 是所选指标的差额。400 表示条件错误或需要澄清，401 表示会话失效，403 表示访问被拒，409 表示数据未就绪或上下文变化，502 表示模型不可用，503 表示上游身份或数据服务异常。查询日志记录账号编号、租户、指标版本、维度和行数，不写问题和金额。

## 5. 模型接入和评测

使用支持 Chat Completions 格式和 JSON 对象输出的获准端点。配置 DATAAGENT_ENDPOINT 完整路径、DATAAGENT_MODEL，按需配置 DATAAGENT_KEY。此模式把用户原文、上次条件和已授权的指标维度字典发给模型，避免在问题中输入敏感信息。程序不附加会话、用户编号、流水或查询结果。周报的 /questions 要求模型返回 metric、groupBy、region、channel 四个字段。[智能问数](dialog.md)使用独立的多轮计划格式。服务端拒绝附加字段、无权维度和非法枚举。澄清或失败不执行查询，仍可手动筛选。模型请求超时 12 秒。

先在本机使用合成数据验证候选模型。在根目录单独创建 `.env.model`，只写上述模型参数，使用以下命令。此方式无需连接平台或业务数据库。默认演示仍用规则，去掉覆盖文件重建即可恢复。

支持 `chat_template_kwargs` 的 Qwen3 推理服务可在模型配置中加入 `DATAAGENT_THINKING_DISABLED=true`，使结构化问数调用发送 `enable_thinking=false`。默认省略该扩展。若输出被截断或内容为空，应用返回 502，不执行计划。使用 `/v1` 作为基地址的服务需补齐 `/chat/completions`。

```sh
docker compose -f compose.yaml -f deploy/model.yaml config --quiet
docker compose -f compose.yaml -f deploy/model.yaml up -d --build --wait
python tests/model_eval.py
docker compose up -d --build --wait
```

[评测脚本](../../tests/model_eval.py)逐题核对计划和金额，包括同义词、上下文追问、空结果和超出范围的问题。模型输出即使合法也可能误解意图，试点需额外使用未参与调优的业务问法盲测。回退模型时删除模型配置并重建接入实例，保留 StaffOS 模式和现行授权。
