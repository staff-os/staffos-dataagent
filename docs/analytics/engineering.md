# analytics 工程设计与验收用例

[返回实现方案](README.md) · [清单草案](pilot-manifest.yaml) · [模拟账本](verify_sales.py)

设计基于 StaffOS 仓库快照 `74f4aef`。下文“现有”仅指仓库源码，未连接部署环境。下文是目标设计。0.2 已落地的四项同步接口、只读视图、会话和策略配置见[接入指南](integration.md)。现阶段使用[运行清单](../../src/main/resources/META-INF/platform-manifest.yaml)，其余接口仍为设计。

## 1. 接入边界与联调顺序

| 现有依据 | 对 BI 实现的约束 |
| --- | --- |
| [示例清单](https://github.com/staff-os/staffos-platform/blob/74f4aef327c5bbd44d64c383c6f5ea73aeeee565/schemas/examples/analytics-manifest.yaml)与[清单规范](https://github.com/staff-os/staffos-platform/blob/74f4aef327c5bbd44d64c383c6f5ea73aeeee565/schemas/product-manifest.schema.json) | 沿用产品键 analytics。示例中的 wujie、3.2.0、MCP 和默认授权只作参考。试点用 iframe-sdk、0.1.0、显式入口和待审批角色。相同产品键只能有一份生效清单 |
| [发现服务](https://github.com/staff-os/staffos-platform/blob/74f4aef327c5bbd44d64c383c6f5ea73aeeee565/platform-iam/src/main/java/io/staffos/platform/iam/manifest/NacosProductDiscoveryService.java)与[合并服务](https://github.com/staff-os/staffos-platform/blob/74f4aef327c5bbd44d64c383c6f5ea73aeeee565/platform-iam/src/main/java/io/staffos/platform/iam/manifest/ManifestSyncService.java) | 拉不到有效正文时可能由元数据合成清单。同步可能使旧资源停用。当前角色模板逻辑按租户 0 查建，试点先核对实际租户及已有权限，不能推断自动给每个租户建角色 |
| [IAM 授权上下文](https://github.com/staff-os/staffos-platform/blob/74f4aef327c5bbd44d64c383c6f5ea73aeeee565/platform-iam/src/main/java/io/staffos/platform/iam/internal/InternalAuthService.java)与[网关规则](https://github.com/staff-os/staffos-platform/blob/74f4aef327c5bbd44d64c383c6f5ea73aeeee565/platform-gateway/src/main/java/io/staffos/platform/gateway/auth/PlatformRbacAuthorizationFilter.java) | IAM 把相对 API 路径拼接到挂载点。前端入口与 API 方法、路径分别匹配。未命中接口规则的请求可能继续下传，BI 必须拒绝未登记操作 |
| [网关动态路由](https://github.com/staff-os/staffos-platform/blob/74f4aef327c5bbd44d64c383c6f5ea73aeeee565/platform-gateway/src/main/java/io/staffos/platform/gateway/routing/IamDynamicRouteDefinitionRepository.java) | 前后端分别剥离两段前缀。首版采用异步任务和短轮询。仅在清单写入 ssePaths、mcp 或超时值不能证明动态路由已经支持对应行为 |
| [认证过滤器](https://github.com/staff-os/staffos-platform/blob/74f4aef327c5bbd44d64c383c6f5ea73aeeee565/platform-gateway/src/main/java/io/staffos/platform/gateway/auth/PlatformAuthenticationFilter.java)与[BFF 用户信息](https://github.com/staff-os/staffos-platform/blob/74f4aef327c5bbd44d64c383c6f5ea73aeeee565/platform-gateway/src/main/java/io/staffos/platform/gateway/auth/BffAuthController.java) | 网关注入身份头。现有签名覆盖用户编号、用户名、租户和角色，未绑定请求路径、组织或时效。用户组织和当前功能权限通过本人会话回查 |
| [门户容器](https://github.com/staff-os/staffos-platform/blob/74f4aef327c5bbd44d64c383c6f5ea73aeeee565/platform-portal/src/components/ProductEmbedContainer.vue)与[账号审计边界](https://github.com/staff-os/staffos-platform/blob/74f4aef327c5bbd44d64c383c6f5ea73aeeee565/docs/portal-management.md) | 复用主题、路由和会话失效消息。现有 IAM 审计不覆盖 BI 查询、分析、分享或下载 |

1. 建独立子产品工程及 Compose。只有 analytics-web 与 analytics-api 接入外部网络 `platform_net`，元数据库仅在 BI 私网。通过网络策略限制业务入口为网关，独立允许 IAM 拉取清单。对外只经网关 20000。
2. 在隔离环境检查同名产品。按[接入规范](https://github.com/staff-os/staffos-platform/blob/74f4aef327c5bbd44d64c383c6f5ea73aeeee565/docs/product-integration-design.md)在开启自动发现前做清单预演，核对新增、停用、角色及待审权限。若已有 analytics，先做迁移映射或更换整套产品键和前缀，不能直接覆盖。
3. 将审核后的唯一清单放在子产品 `META-INF/platform-manifest.yaml`，内部提供 `GET /.well-known/staffos-manifest.yaml`。确认返回正文后，analytics-api 注册 Nacos，设置 `staffos.product=true`、`staffos.product-key=analytics` 与 `staffos.manifest-path`。检查实际拉取结果、路由刷新和角色审批。审批完再分配用户，并在 BI 单独授权资产。
4. 网关把 `/apps/analytics/` 转到 analytics-web，把 `/api/analytics/queries` 转到 analytics-api 的 `/queries`。前端使用固定资源前缀及 hash 路由，工作区入口 `/workspace/analytics`。只从 `/auth/me` 的授权产品进入，禁止从集成目录补入口。
5. 使用 `staffos-platform-portal-v1`。校验同源和窗口对象。接收 PORTAL_INIT、THEME_CHANGE，发送 ROUTE_SYNC、SESSION_EXPIRED。消息不含凭据与查询数据。验证从其他产品双向切换、刷新、退出时的顶层标题和迟到消息。

## 2. 最小权限与请求生命周期

**首版只接受登录用户的同源会话。** 网关继续清理客户端伪造头并签名。BI 通过受限的网关到服务通道接收请求，使用当前请求中的本人会话向固定内网网关地址回查 `/auth/me`，不转发其他 Cookie，不跟随重定向。核对 userId、tenantId、账号状态、产品、入口及操作权限。身份不一致、无个人会话或上下文缺失时拒绝。业务服务不持有平台内部通用令牌。需独立验签的环境先由底座提供产品专用验签方案，不能把全局令牌分发给子产品。写请求还需同源校验和防跨站请求伪造校验。

**权限计算顺序。** 先检查账号与功能，再检查当前租户、项目成员、主题使用、数据集、指标、维度、作品操作。任一必需许可缺失即拒绝。行范围用租户谓词与已授权区域集合、用户过滤条件取交集。允许的多条区域授权先并集，再扣除显式拒绝。列权限取最严格规则。查询、预览、字段提示、联动、排序、导出、历史结果、模型上下文都使用同一策略。平台超级管理员也必须有 BI 数据范围。

**长任务的身份。** 第一版使用进程内有界队列，短期会话只放请求执行上下文，禁止写入数据库、日志和任务消息。入队、执行前、返回前重新核对权限。若范围变化则丢弃旧结果并要求重算。进程重启将遗留 RUNNING 标记中断，由用户重试。平台权限变更受[网关缓存与账号策略](https://github.com/staff-os/staffos-platform/blob/74f4aef327c5bbd44d64c383c6f5ea73aeeee565/docs/portal-management.md)约束，应实测广播及漏收时的失效时间。紧急停用还需 BI 本地立即拦截。

**默认拒绝与参数化。** 对照 [OWASP 授权指南](https://cheatsheetseries.owasp.org/cheatsheets/Authorization_Cheat_Sheet.html)及 [SQL 参数化指南](https://cheatsheetseries.owasp.org/cheatsheets/SQL_Injection_Prevention_Cheat_Sheet.html)，在构建时校验接口与清单一一映射。表名、字段名和排序方向必须来自服务端白名单。用户值采用绑定参数。试点禁止任意 SQL、动态函数、个人上传脚本和自由网络访问。

## 3. 接口与查询协议

统一前缀 `/api/analytics`，权限码统一加 `analytics:`。星号表示一个路径段。新建请求以租户、用户、操作和 Idempotency-Key 幂等。相同键不同内容返回 409。对话及探索异步执行，看板首版同步且有时限。查看者只能运行固定看板允许的参数，不能借渲染接口提交任意计划。

| 方法与相对路径 | 权限后缀 | 输入与行为 |
| --- | --- | --- |
| `GET /catalog` | `catalog:read` | 仅列出有权浏览的主题、指标、维度、可用操作及数据水位 |
| `GET /dashboards` | `dashboard:list` | 只列样板和本人的草稿 |
| `GET /dashboards/*` | `dashboard:read` | 按对象权限返回布局与允许查看的字段，不带作者数据快照 |
| `POST /dashboards/*/render` | `dashboard:render` | 输入版本和允许变化的筛选，服务端读取固定计划，返回组件结果与证据 |
| `POST /queries` | `query:run` | 提交结构化计划，返回 202 和 runId |
| `POST /questions` | `chat:ask` | 输入 question、topicVersion、parentRunId，返回 202 和 runId |
| `GET /runs/*` | `run:read` | 按本人、租户和当前许可回查进度、澄清项或结果 |
| `POST /runs/*/cancel` | `run:cancel` | 中止排队或执行中的任务，重复取消无副作用 |
| `POST /runs/*/feedback` | `run:rate` | 记录类型和脱敏反馈，关联版本与计划摘要 |
| `POST /dashboards` | `dashboard:create` | 只接受本人有权使用的计划引用及受限布局 |
| `PUT /dashboards/*` | `dashboard:update` | 要求 If-Match，版本冲突返回 409，首版仅作者可改个人作品 |
| `POST /metrics/drafts` | `metric:draft` | 提交表达式、依赖与测试，预检查后生成草稿 |
| `POST /metrics/*/publish` | `metric:publish` | 按草稿版本复核、对账、双人审批并原子切换生效指针 |
| `GET /audit/events` | `audit:read` | 限租户分页查询脱敏事件，默认不含问题、参数值或结果 |

角色模板共四个。查看者获取目录与看板能力，分析师额外具有问数和个人制作能力。指标负责人、审计员各自只获入口及本职能力。草稿作者不得审核本人提交的版本。首版的数据连接、主题内容、项目及行列策略由受控配置导入，发布时校验引用并记录版本。相应管理界面后续开发。

### 查询计划示例

```json
{
  "topic": "sales",
  "topicVersion": 3,
  "metric": "net_sales",
  "metricVersion": 2,
  "groupBy": ["region"],
  "period": {"kind": "previous_complete_week", "compare": "previous_period"},
  "filters": [],
  "order": {"by": "delta", "direction": "asc"},
  "limit": 50
}
```

模型只能建议这些值。服务器拒绝多余字段、未知操作、未授权的版本及任意 SQL。版本必须属于指定主题。日期以服务器业务时钟确定，时区与周起点来自日历。相对日期随刷新变化，追问默认沿用根问题的绝对区间和批次。跨批次时提示重新执行。对话分支只继承已确认条件，不继承前一轮授权。

以试点问题为例，编译器选择同一完整批次，生成类似下列只读查询。冒号参数由服务端绑定。只用聚合结果做差，先完成全范围核对再排序和截取。对应金额字段为正整数分。

```sql
WITH scoped AS (
    SELECT region, kind, amount_cents,
           CASE WHEN posted_day < :split_day THEN 'previous' ELSE 'current' END AS period_key
    FROM sales_event_v
    WHERE tenant_id = :tenant_id AND batch_id = :batch_id
      AND region IN (:allowed_regions)
      AND posted_day >= :from_day AND posted_day < :until_day
      AND state = 'SUCCESS' AND kind IN ('PAY', 'REFUND')
)
SELECT region, period_key,
       SUM(CASE WHEN kind = 'PAY' THEN amount_cents ELSE 0 END) AS paid,
       SUM(CASE WHEN kind = 'REFUND' THEN amount_cents ELSE 0 END) AS refunded
FROM scoped
GROUP BY region, period_key
```

此处的 batch_id 指覆盖两期的完整快照。若上游只发布日增量，则固定每个入账日的批次清单后再取数。空授权在查库前拒绝。完整周的缺失分组只有在数据契约确认“没有流水等于零”时才补零。无完整批次返回 DATA_NOT_READY。未知维度进入已授权的“未分类”桶。金额用十进制或整数分计算，展示时统一四舍五入。

### 任务返回与追问

```json
{
  "runId": "demo-week-01",
  "state": "SUCCEEDED",
  "evidence": {
    "metric": "net_sales@2",
    "topic": "sales@3",
    "batch": "demo-20261213",
    "zone": "Asia/Shanghai",
    "dates": ["2026-11-30", "2026-12-07", "2026-12-14"],
    "scope": "授权范围合计",
    "unit": "CNY_CENT"
  },
  "rows": [
    {"id": "r1", "region": "华东", "previous": 60000000, "current": 35000000, "delta": -25000000},
    {"id": "r2", "region": "华北", "previous": 40000000, "current": 45000000, "delta": 5000000}
  ],
  "total": {"previous": 100000000, "current": 80000000, "delta": -20000000},
  "chart": {"type": "bar", "category": "region", "value": "delta"}
}
```

- 任务状态依次为 QUEUED、PLANNING、EXECUTING、SUCCEEDED。歧义返回 NEEDS_CLARIFICATION 和授权候选，用户选择后新建关联任务。终止状态另有 DENIED、FAILED、CANCELLED、EXPIRED。历史入口读取时重新鉴权。
- 输入“只看线上”仅增加渠道条件。“换成华北”先核对区域范围。输入“为什么下降”时固定两期，按配置逐维计算差额。若展示前 N 项，需要展示“其他”的合并差额。非可加指标禁止套用求和法。
- 回答把事实、计算结果、待验证解释分段。事实必须指向行号和字段。若权限不足或结果为空，不调用模型补数。模型超时回退到条件表单，查询超时可收窄时间范围重试。

## 4. 数据表与版本设计

所有业务表带 tenant_id，跨表引用校验同租户。主键由 BI 生成，平台编号只作外部引用，不建跨库外键。下列为逻辑表分组，实施时通过 Flyway 维护。

| 对象 | 关键字段与约束 |
| --- | --- |
| source、dataset_version、field | 连接密钥引用、视图白名单、粒度、字段映射、列级别、主键、批次规则。数据集编号与版本唯一 |
| metric_version、metric_dependency | 公式树、单位、时间规则、责任人、测试摘要、发布人、依赖版本。租户内编码与版本唯一，校验依赖无环 |
| project、topic_version、topic_binding | 项目成员、主题版本、可用数据集与指标、维度、同义词、规则和生效指针。已发布引用锁定版本 |
| resource_grant、data_policy | 主体、对象、动作、允许或拒绝、行域、列策略、有效期、策略版本。按主体和资源索引 |
| question_template、evaluation_case | 问法组、填写槽位、计划、图形、审核状态。独立测试集不进入检索库或示例提示 |
| conversation、analysis_run、feedback | 用户、父任务、幂等键、时间边界、批次、脱敏计划、策略摘要、模型版本、耗时与错误分类 |
| dashboard_version、widget | 所有人、乐观锁、布局、查询定义、可改参数、互动映射。版本号唯一，作品不携带作者权限 |
| audit_event、usage_ledger | 追踪号、主体、动作、对象、决策、数据范围摘要、返回行数、模型用量。按租户和时间检索 |
| 第二阶段的 subscription、delivery | 接收主体、相对日历、频率、时区、授权状态、执行窗口、状态、重试次数。订阅与时间窗口及接收者联合唯一 |

授权数据不进入前端持久缓存。首版关闭跨用户查询缓存。后续缓存键至少覆盖租户、用户、权限摘要与版本、计划摘要、口径版本、绝对日期和批次。读取前先鉴权。缓存失效不影响正确性。原始问题和模型输入默认不进入审计，需复现时使用经审批的脱敏样例。

## 5. 异步交付、性能与运维

**新增后台身份能力是订阅前置条件。** 当前个人会话不能直接用于长期任务。拟由底座提供限定产品、主体、用途、有效期的授权校验接口。调度器拿任务标识复核发起人、接收者、作品和数据范围，取各方允许范围的交集。身份失效时暂停。未具备可靠后台授权时仅做用户登录后的个人提醒，不保存用户凭据，不使用管理员身份代跑。

**调度。** 以业务时区计算触发窗口，事务领取和唯一键防重复。批次未齐先等待，超时通知维护人。临时故障有限重试，权限拒绝不重试。每次发送前再校验接收者，消息只含需登录的入口。每位接收者单独记录，撤权后旧链接重新检查。外部附件默认关闭。

**运行预算。** 建议试点限制单人同时运行 2 个任务，单次 3 个维度、500 组结果、90 天范围、查询超时 15 秒。联动请求合并去重，取消传递给 JDBC。限制最大扫描范围和连接数，不能单靠 LIMIT 控制扫描成本。记录排队、模型、编译、数据库、渲染五段耗时，按实际硬件调整。高频看板持续超标时先检查查询计划，再测试预聚合。

**发布与恢复。** 离线包包含固定版本镜像、迁移脚本、配置占位、清单、驱动许可清单和回退说明。数据库、推理端点、网络和密钥引用由运行环境提供。部署前备份 BI 元数据并演练恢复。先在隔离环境检查清单差异，再按项目灰度。故障时关闭新模型、回切已验证口径与前端镜像。权限变更独立维护，回退业务版本不得恢复已撤销权限。

## 6. 测试与责任分工

| 编号 | 场景和操作 | 通过判据 | 主责 |
| --- | --- | --- | --- |
| I01 | 未授权、仅子权限、仅入口、角色获批四种身份直达门户与 API | 产品列表、网关结果和 BI 操作许可分别符合预期。仅入口用户不能查询 | 平台 |
| I02 | 双向切换产品、刷新、退出、切换深浅主题 | 顶层标题准确，旧 iframe 不能覆盖，消息无凭据 | 前端 |
| I03 | 账号到期、强制改密、角色撤销、运行中收窄行域 | 旧会话重新检查，权限失效后不交付旧结果。记录实际生效延迟 | 平台 |
| D01 | 同金额两单、多次部分退款、跨周退款、撤销、跨租户 | 净额与账本一致，去重单数正确，时间区间左闭右开 | 数据 |
| D02 | 订单多行与多笔退款关联，重复维表键 | 拒绝存在重复聚合风险的模型或先分别汇总，账实一致 | 数据 |
| D03 | 前期为零、负值、无记录、数据延迟、缺失渠道 | 无虚构百分比，区分缺数和零，完整维度差额能核回总数 | 后端 |
| A01 | 标准问、同义问、追问、条件撤销、歧义词、无效字段 | 逐条比对完整计划和数值，歧义可纠正，越权字段不暴露 | AI |
| A02 | 模型服务中断或生成非法计划 | 非法计划不执行，字段探索和保存过的看板可用 | AI |
| P01 | 华东经理、跨区经理、纯管理员、多角色用户轮流打开同一看板 | 总计和候选值跟随当前范围。只读者不能自定义计划，审计员不可读业务结果 | 测试 |
| P02 | 复用历史编号、撤销专题权限、查看上一版本、双人同时保存 | 他人结果不泄露，旧授权不复活，版本冲突提示合并 | 测试 |
| O01 | 20 并发、慢查询、取消、重启、备份恢复 | 按主文门槛出具测量报告，无僵尸任务和重复发布，恢复前后口径一致 | 运维 |
| S01 | 第二阶段定时重试、接收者离职、授权更改、推送后撤权 | 同窗口无重复消息，无效身份停发，旧链接不能继续读数 | 后端 |

仅复算模拟账本时，在仓库根目录运行 `python docs/analytics/verify_sales.py`，只依赖 Python 3 标准库。脚本验证金额和部分边界，不代替 PostgreSQL 真实执行、网关联调、权限测试、模型盲测或压测。开发期把上述用例纳入持续集成，保存环境、版本、输入批次、独立基准与失败证据。
