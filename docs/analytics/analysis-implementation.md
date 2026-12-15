# 分析工作台的实现与验收

2026-12-14 · 基于 1.3 源码。对应[产品设计](analysis-task.md)、[验收条件](task-engineering.md#task-tests)与[操作指南](workflow.md)。本次范围是本机演示和隔离接入环境。共享门户上的既有版本需另行升级。

## 用一次销售分析试用

1. 打开「深度分析」问“上周销售额是多少”。选净销售额，查看扣除退款后的 80 万元，再和前一周的 100 万元比较。也可输入 `@` 搜索本人可用的指标。
2. 点「下钻 华东」看到 35 万元。按渠道拆分和按实收、退款拆分都解释同一笔 25 万元的下降，不能相加。问“是否与促销有关”时，系统指出还缺哪些资料。
3. 点「只看线上」得到 25 万元。回第一步点华北，得到 45 万元。原来的华东线上分支仍可打开。后续从「继续分析」打开个人步骤，或保存为路径后到「作品」查找。
4. 在华东线上步骤输入“每周提醒我”。核对周期、时间字段、分组、筛选和站内提醒时间。取消不会保存，确认后可在报告页修改、暂停、恢复或取消。发给同事复核时，先创建看板，再走项目分享。
5. 在「数据目录」搜索指标、模型或提交业务知识。需要新权限时，在「待办」填写用途。可审批的人从同一个工作台核对成员和授权策略。审批通过后本人重新检查权限。不能自行批准。

| 原有体验 | 当前源码 |
| --- | --- |
| 追问要换页，回退后容易丢失后续条件 | 分析页内追问。保留父步骤，跨页携带有效条件与批次，双维或自定义筛选留在分析页 |
| 路径、看板、订阅分别查找 | 「作品」按名称、本人、项目、收藏筛选。打开时按查看者权限重算 |
| 等待数据时需要自己记住条件 | 从「待办」处理澄清、申请、缺批次和复核。刷新时检查账本覆盖范围，显示“批次已就绪”后由本人重试 |
| 重复分析需要手工执行多步 | 将已保存的路径提交复核，发布为分析技能。执行前能看到步骤，每次重新检查权限 |

## 配置和数据边界

- [运行清单](../../src/main/resources/META-INF/platform-manifest.yaml)和[反向代理](../../deploy/nginx.conf)都要更新。表中省略权限前缀 `analytics:` 和 API 前缀 `/api/analytics`。仅在接入环境配置实际授权。不要把本机无认证演示注册到共享平台。
- [V5 迁移](../../src/main/resources/metadata/V5__analysis.sql)只在 BI 元数据库建立运行表和模型用量表。运行表以租户、本人、提交号区分记录。只记录结构化条件、父步骤、图形、状态、批次、反馈类别与时间，不保存问句原文或业务结果。筛选值和申请用途仍可能敏感。H2 演示重启后清空。
- 本人最近 100 次运行按当前权限过滤。个人路径最多 8 步，旧路径缺少父编号时按前一步回退。恢复运行时只沿可见的最近记录回溯。重试会新增运行，同一运行号重复提交只给回执。单实例在重启时将未完成运行标为中断。未提供多实例协同取消。
- 打开 `#task=<运行号>`、`#board=<看板号>`、`#notice=<订阅号>` 或 `#review=<申请号>` 时重新验证。链接本身不给权限。侧栏可置顶数据连接和运行管理，浏览器仅记住入口名，切换账号后仍按可用权限过滤。

| 动作 | 接口与许可 | 服务端处理 |
| --- | --- | --- |
| 继续分析、反馈与停止 | `GET /tasks`、`POST /tasks/run`、`/tasks/feedback`、`/tasks/cancel`。依次需 `task:read`、`task:run`、`task:feedback`、`task:cancel` | 在深度分析许可之上逐项校验。未配置任务读写许可时可沿用 `/studies/run`，无自动历史 |
| 申请和复核 | `GET/POST /requests` 需 `request:read`，写入另需 `request:submit`。`/requests/inbox`、`/data/access` 关联申请需 `request:review` 与 `access:manage`。`/requests/reject` 另需 `request:reject` | 无数据策略时只允许获准的会话处理自己的申请。批准与授权同一事务，绑定成员、申请版本和策略版本 |
| 知识、推荐和技能 | `/guides`、`/guides/submit`、`/guides/review`、`/guides/run` 对应 `guide:read`、`guide:submit`、`guide:review`、`guide:run` | 使用已发布版本。知识可从本地文本或 Markdown 选一句，文件上限 64 KiB，仅提交选中文字和来源。部门来自会话。技能只使用受控查询。发布需另一位有复核权限的维护者 |
| 模型用量 | `GET /usage` 需 `usage:read` | 默认每人每月 100 万 Token。调用前按请求字节数加 256 预留，收到实际用量后结算。无用量时保留待核对额。相同 `Idempotency-Key` 不重复扣款。达到限额仍可手动选择指标 |
| 可选活动证据 | `/calendar`、`/calendar/enable`、`/calendar/call` 对应 `calendar:read`、`calendar:enable`、`calendar:call` | 先由部署方配置，再由本人启用并确认日期。仅将起止日传给指定的只读活动日历。返回内容只作线索，失败不改变收退款计算 |

后端环境变量 `DATAAGENT_MONTHLY_TOKENS` 控制月度额度。仅在接入模式下可配置 `DATAAGENT_CALENDAR_ENDPOINT` 和 `DATAAGENT_CALENDAR_TENANT`。默认不连接外部日历。只支持 [MCP 2025-06-18 的 HTTP JSON 响应](https://modelcontextprotocol.io/specification/2025-06-18/basic/transports)，依次[初始化](https://modelcontextprotocol.io/specification/2025-06-18/basic/lifecycle)、[列举和调用工具](https://modelcontextprotocol.io/specification/2025-06-18/server/tools)。仅接受带只读声明的 `activity_calendar`，输入 `start` 和 `endExclusive`，输出 `structuredContent.source` 和 `description`。无任意工具地址输入或通用脚本执行。

## 回归记录

本轮后端 20 项测试、双区域账本 7 项复算、规则问数 7 题全部通过。前端类型检查与构建、Compose 配置检查、桌面和手机浏览器回归、PostgreSQL 隔离联调通过。隔离联调另对 10 个指标做了 30 组对账。

[后端用例](../../src/test/java/io/staffos/dataagent/AnalysisTaskTest.java)、[浏览器回归](../../tests/smoke.py)、[隔离联调](../../tests/integration.py)和[账本复算](verify_sales.py)分别覆盖下列行为。双区域样本的金额单位为万元，接口按分比较。联调使用隔离 PostgreSQL、模拟身份服务、模型和活动日历。

| 用例 | 核对项 |
| --- | --- |
| T01 | 同身份问句、指标查询、仪表板的总额一致，当期 80，前期 100 |
| T02 | 华东 35 → 线上 25 → 总览 80 → 华北 45 → 原分支 25 |
| T03 | 华东实收少 20、退款多 5，线上少 20、线下少 5。两种拆分分别对平，促销问题提示缺少证据 |
| T04 | 双维查询不丢条件。挂起旧问句，切至华北后放行旧响应，仍显示 45 |
| T05 | 周报账号、缺数据目录许可的账号和限华东账号，分别检查入口、接口拒绝与候选范围 |
| T06 | 同一项目看板分别为 80、35。撤权后看板、任务列表及报告下载被拒绝 |
| T07 | 离开后重开待澄清步骤。模拟批次不完整和恢复，检查等待、可重试及重算。旧批次不能直接生成固定报告 |
| T08 | 无策略账号申请，重复申请去重。撤销、退回、错成员、重复批准和授权后范围分别验证 |
| T09 | 取消预览不新增订阅，确认重试只得一个模板，当期只提醒一次，下一周期缺数据时拒绝取数 |
| T10 | 同一调用不重复记账，模型额度用完返回 429，手动查询仍得 35。技能停用或日历故障时不得返回对应结果 |

复现时先运行 `mvn test`、`npm --prefix web run build` 和 `docker compose config --quiet`。浏览器用例先执行 `mvn -Pstandalone package -DskipTests`，再执行 `python tests/smoke.py`。隔离联调先执行 `mvn package -DskipTests`，再执行 `python tests/integration.py`。本机需有 Chromium、Python Playwright 和 Docker Compose。

**适用范围**　当前验证不覆盖真实门户部署、真实模型准确率、多人试用或生产容量。旧指标版本不可用时需重新选择，不自动迁移。反馈按步骤记录，未自动生成回归题。通知仅限站内，不提供外发、签发快照或跨任务画布。
