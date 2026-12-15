# DataAgent 运维手册

## 启动与回退

交付包面向 Linux amd64 和支持 !reset 的 Docker Compose。压缩包外的 .sha256 文件校验整个包，解压目录中的 SHA256SUMS 校验每一项。仅在受信任的构建机运行打包脚本。部署包中不含用户配置、凭据或业务数据。

```sh
sha256sum -c StaffOS-DataAgent-1.38.0-linux-amd64.tar.gz.sha256
tar -xzf StaffOS-DataAgent-1.38.0-linux-amd64.tar.gz
cd StaffOS-DataAgent-1.38.0-linux-amd64
sha256sum -c SHA256SUMS
docker load -i images.tar
docker compose -f compose.yaml -f deploy/offline.yaml config --quiet
docker compose -f compose.yaml -f deploy/offline.yaml up -d --wait --no-build
```

上述命令启动本机模拟账本，默认只绑定 127.0.0.1:21120。严禁把模拟服务接到共享门户。按[接入指南](integration.md)和[数据中心](data-center.md)另建接入项目，提供审批后的只读库、授权和网关配置。元数据库使用独立私网 PostgreSQL。参照下列文件顺序，在 StaffOS 接入模式准备与平台相连的受控网络覆盖文件。外部只读连接登记另外叠加 deploy/connections.yaml。应用进程以 10001 身份运行，挂载文件限制为该身份可读。首次部署同步清单前要预演变化，确认现有资源没有被废弃。后续在平台为需要的人员单独授权。

```sh
export COMPOSE_PROJECT_NAME=staffos-analytics
export COMPOSE_FILE=compose.yaml:deploy/offline.yaml:deploy/staffos.yaml:deploy/offline-meta.yaml:portal-network.yaml
docker compose config --quiet
docker compose up -d --wait --no-build
docker compose ps
```

验证健康检查、清单、匿名拦截和真实平台账号访问。出错时回切旧版镜像和静态资源，同步匹配的产品清单，保留投产后的权限撤销记录。先在临时库验证新旧版本兼容性，禁止直接恢复旧库覆盖现网授权。

## 备份与恢复

### 上传库和元数据库同批备份

使用 Linux、Python 3.10 以上、本机 Docker Compose，在部署目录设置相同的 COMPOSE_FILE 和项目名称。需要可访问本项目的 Docker 容器。备份目标应是仓库外仅限运维人员的加密存储。先核对备份范围和可用空间，再执行以下命令。

```sh
umask 077
bundle=$(bash deploy/backup.sh /受控备份目录 --with-files) || exit 1
printf '%s\n' "$bundle"
bash deploy/verify-restore.sh "$bundle"
```

1. 完整备份用 [PostgreSQL 导出快照](https://www.postgresql.org/docs/16/functions-admin.html#FUNCTIONS-SNAPSHOT-SYNCHRONIZATION) 和 [pg_dump 的快照参数](https://www.postgresql.org/docs/16/app-pgdump.html) 同步文件目录和元数据。只从当前服务的 `/app/files` 复制已登记、导入后只读的上传库。并发删除导致缺文件时整批失败，应重试。旧版文件无导入时摘要，创建备份时会提示数量。新版会把文件关闭后的 SHA-256 写入独立元数据库，在线读取和备份时分别核对。
2. 最终目录包含 `metadata.dump`、`files/`、`inventory.json` 和校验文件。先写入临时目录，全部完成后改名。清单中的 API 镜像 ID 对应创建备份时的应用，涉及上传库时应独立保留该镜像。这里不复制个人物化结果、业务库、原始上传文件、IAM 投影、策略文件、直连密钥或部署凭据。备份含业务数据、用户编号、授权、历史与运行日志，禁止提交到代码仓库。校验值不能代替签名，请把打印的清单摘要独立保存到受控系统。
3. 演练时应从可信来源取回此批备份。可设置 `RESTORE_INVENTORY_SHA256` 使用外部保存的清单摘要，`RESTORE_IMAGE` 指定本机同版本 PostgreSQL 镜像。演练使用无网络的临时数据库，检查资产、变更记录、直连密文结构、文件绑定及迁移。在另一个无网络、只读容器中打开上传库，核对清单、字段、行数、租户及区域渠道一致性。旧文件只能核对备份时摘要、结构和范围，无法追溯导入后的历史变动。容器需要足够临时内存，操作主机要保留校验所用的原始 API 镜像。不会拉取镜像。
4. 需要迁移时，使用 `python3 deploy/recovery.py extract "$bundle" /新位置/files` 再次验证并提取到**不存在**的新目录，给服务 UID 10001 配置目录与文件读写权限。按下节流程把同批 `metadata.dump` 恢复至新库。恢复时暂停服务调度，在当前 IAM、授权策略、密钥和外部视图逐项验证后重建必要的物化结果。先核对模型、行列范围及关键指标，再切换。保留原库和原目录直到回退窗口结束。该命令不会执行切换。

### 单独备份元数据

不带 `--with-files` 的旧式 `bash deploy/backup.sh /受控备份目录` 只产生元数据库备份和校验值，缺少上传库，不能单独完整恢复含文件连接的部署。

```sh
export RESTORE_IMAGE=staffos-dataagent-postgres:1.38.0
bash deploy/verify-restore.sh /受控备份目录/dataagent-时间戳.dump
```

校验脚本使用无网络、临时存储的容器，创建不可登录角色，验证迁移成功和资产快照一致性。直连配置不进入变更历史，单独检查其密文结构、快照隔离和同租户数据源关联。此检查不能代替用原密钥进行连接验证，密钥需另行保管。演练结束自动销毁临时容器。正式恢复到新的空数据库时重新创建 bi_metadata 角色并由环境注入新凭据，执行 pg_restore 的单事务模式，核对权限、资产、撤销记录与对账结果后再切换连接。

## 查询、任务与告警

- 运行管理需初始化授权账号和 analytics:ops:read，切换模型另需 analytics:model:manage。审计事件按租户隔离。队列和缓存的总数反映当前进程，不展示其他租户的业务明细。近 24 小时统计失败、慢请求、模型调用次数和服务端返回的 Token 数。供应商不提供用量时显示 0。错误、服务端失败和超过 5 秒的操作写入日志，界面可筛选最近 80 条事件。事件只记录操作名、用户编号、状态、耗时与用量，不记录请求正文、结果或会话。
- 模型选择限定为当前服务端 DATAAGENT_MODEL 和同一推理地址额外登记的 DATAAGENT_MODELS，后者使用逗号分隔。备选名称需提前核实确有对应服务。模型和提示策略按租户保存，切换时检查修订号。standard-v1 使用默认提示，strict-v2 加强澄清约束。无端点时本机使用固定规则。
- 在「指标中心」分析页选择「后台查询」。需要原有数据和查询权限以及 analytics:run:submit、analytics:run:read。中止任务需 analytics:run:cancel。当前支持单应用实例、4 个并发工作线程、32 个排队位置，每个账号最多同时运行 2 个任务，超限返回 429。取消传递至 JDBC。任务提交、执行、返回和轮询均验证身份。排队与结果保留在进程内，5 分钟后回收。离开页面停止轮询，正在运行的任务在超时或取消前仍会执行。重启时未完成任务标记为中断，已完成任务需要重新运行获取结果。数据库只存状态，不存会话。
- 仅完整且不可变的账本批次使用 5 分钟进程内缓存，最多 512 项，每项最多 100 个分组。缓存键绑定当前账号、租户、权限、数据集、版本、查询条件和批次。读取前后检查授权与批次。外部实时视图不使用此缓存。更正已发布批次必须生成新批次号。

## 百万行预汇总

可选优化供 PostgreSQL 销售分析库使用。在批准的分析库中由库负责人检查 [rollup.sql](../../deploy/rollup.sql) 并建立物化视图。按租户、批次、入账日、区域、渠道、类型和状态分组，保留金额合计、最小、最大和非空数量。仅内置销售指标可命中，其他指标和原始预览仍按原视图查询。读者仅需 SELECT。确认新数据加载完成，刷新物化视图并对账无误后，才将对应批次标为 complete。仅此时启用 DATAAGENT_ROLLUP=true。无法保证刷新顺序的分析库保持关闭。切换设置后重建应用容器。确认完整批次、原始事件和汇总金额、笔数一致。

## 构建与验收

构建机先生成 Java 包和 web/dist，执行 `docker compose build`，本地准备 postgres:16-alpine，运行 `python3 deploy/release.py`。压缩包包含固定标签的镜像、镜像 ID 清单、Java 库摘要、可提取的许可与声明、驱动清单、迁移、部署模板、产品清单与运维文档。仅用于内部测试交付，进一步分发前核对各组件相关条款。脚本不打包推理服务或 StaffOS 本身。

- `python tests/integration.py` 校验隔离 PostgreSQL 和网关模拟，`python tests/integration.py --rollup` 另检预汇总及重启。包含模拟慢查询，结束后释放临时项目。
- `python tests/benchmark.py 1800` 与 `python tests/benchmark.py 1800 --rollup` 分别运行明细和预汇总对照。使用 100 万合成事件，20 个隔离账号循环执行结构化查询和两张看板接口，每个用户每秒至多发起一次请求。前 3 次为该用户的冷访问，之后为持续访问。测量 HTTP 响应时间和错误数，不包括浏览器绘制。每 30 秒写入 target/performance*.json。计时结束后独立复算 10 项内置指标在两周、四个区域与渠道组合及合计上的 100 个数值。模型服务另用[问数评测](dialog.md)验证，不对共享推理服务施加并发压测。
- 压测过程中查找对应临时项目的模拟网关本机端口，执行 `python tests/browser_perf.py 端口号`。脚本用 Chromium 依次模拟 20 个已登录账号，等待应用首页就绪后分别打开两张看板，测量点击至图表可见的时间。输出为 target/browser-perf.json。请勿将测试身份用于共享网关。
- `python tests/integration.py --recovery` 在隔离库导入两份合成文件，再验证恢复、提取、错配、缺失、校验失败、外链和原目录保护。单元测试另验字段结构相同但内容不同的上传库。
- 线上验收仍需业务部门核实实际指标、历史数据和试点用户授权，定期评估日志与元数据的保留周期，按组织要求归档。

## 后台调度授权

仅在 StaffOS 接入模式使用。平台管理员在平台信任域运行 `deploy/iam-projector.yaml`，单独的 Compose 项目无监听端口。分析服务不连接平台数据库，也不得接收内部令牌。平台预先准备受控的环境文件（含 PLATFORM_INTERNAL_TOKEN），将 IAM_NETWORK 和 IAM_ORIGIN 配置为平台内的受信网络与 IAM 地址。默认平台私网为 platform_net，跨主机使用 HTTPS。离线环境另外预装经审核的 Python 3.12 slim 镜像，可用 IAM_PROJECTOR_IMAGE 锁定仓库摘要。

在发布包根目录执行。示例中的平台文件路径只供平台维护人员使用，勿将其复制到产品目录。初始化策略 .policy.json 为预先批准的账号清单，属组 10001 可读，拒绝重复身份。StaffOS 默认租户编号 0 是有效的精确值，不代表所有租户。用户编号须为正整数。生产环境按最小需要分配申请和复核角色，每个租户至少两人。命令假设两个项目共用一台受控主机。

```sh
export IAM_POLICY_FILE="$PWD/.policy.json"
export IAM_VIEW_DIR="$PWD/.iam-view"
install -d -m0750 -o10002 -g10001 "$IAM_VIEW_DIR"
docker compose --env-file /secure/platform.env -p staffos-analytics-access -f deploy/iam-projector.yaml config --quiet
docker compose --env-file /secure/platform.env -p staffos-analytics-access -f deploy/iam-projector.yaml up -d --wait --pull never
# 这里应已设置上文的产品 COMPOSE_FILE，持久化时只在其末尾追加一次只读覆盖文件。
export COMPOSE_FILE="${COMPOSE_FILE:?}:deploy/scheduling-access.yaml"
docker compose config --quiet
docker compose up -d --no-build --no-deps --wait analytics-api
docker compose exec -T analytics-api sh -c 'test -r /run/staffos-access/entitlements.json && test ! -w /run/staffos-access/entitlements.json && test -z "$PLATFORM_INTERNAL_TOKEN"'
```

适配器只按初始化名单查询 IAM 上下文，上限 512 个身份、并发 6 个。使用独立输出目录和 0640 文件原子替换。只存租户、人员和主组织编号、管理与发布资格、核验和到期时间、随机授权标记。目录不可对外发布。同步耗时与失败会占用 75 秒有效期，部署前实测整轮延迟，保持时钟同步。更新以单文件挂载的策略、脚本或平台凭据时重建对应容器并检查健康状态。不要把授权结果备份回滚成较早版本。

在工作台核实授权时间和独立复核资格。同步不可用时检查平台网络、时间、挂载组权限和适配器健康状态，日志只记录故障类别。授权过期时服务任务拒绝取数，个人会话与常规直查另行校验。处理恢复按[告警处置](data-center.md#调度撤权与告警处置)重新申请。回退到未校验动态授权的旧版前先撤销全部服务任务。验证用例见 `python3 tests/test_iam_projection.py` 和 `tests/integration.py --rollup --timer`。

## 账本连接与批次复核

从「数据治理 → 运行管理」展开「账本连接与批次复核」。数据是当前 API 实例启动以来的汇总，只有具备运行管理权限的管理员可以查看。各租户共用进程计数，不包含人员、连接地址、批次号和业务值。

- 内置账本连接池上限 6。明细和周报聚合在借连接前先排队，同时最多 4 个，等待上限 8 秒。单独保留结构和批次检查的处理余量。外部连接池的限制见下节。
- 结构按租户合并，完整批次号按租户和周末边界合并。排队等待上限 4 秒。只有读取开始前一起等候的检查可以共用同一次数据库读取。已开始或已完成的读取不接收后来者，查询结束后的复核仍重新读库。用户授权标记和业务结果单独计算。
- 观察请求数、实际读库数、合并次数、排队人数和超时数。出错的读取不会变成正常结果。计数中「读库失败」也包含数据批次不完整等主动拒绝。「接口捕获数据库异常」汇总各接口未在业务层处理的数据库异常。二者统计口径不同，不可相加。
- 连接不足或数据库异常时不返回部分结果。未单独处理的 JDBC 异常由统一入口返回 503 和 `Retry-After: 2`。先核实读库账号、连接和慢查询，再重试读取。写入遇到通信故障时先刷新作品或修订，不要自动重放。批次不完整仍按 409 处理。

用 `python tests/integration.py --ledger-capacity` 在本机临时 PostgreSQL 验证慢批次、不同身份、撤回视图读取和恢复，严禁把故障注入指向共享服务。`python tests/benchmark.py 1800` 即使有 HTTP 失败也会尝试核验 100 个业务值，单独保存失败数、数值核对数、连接和结果缓存统计，任一失败整体退出非零。

## 外部连接池排队

PostgreSQL 和 MySQL 的每个活动池限制 4 个物理连接，最多同时受理 8 个借用流程。队列已满时返回 429，服务调度按原有退避计划重试。查看[运行情况和排查说明](data-center.md#连接运行情况与同库复用)。使用 `python tests/source_load.py` 在独立临时库复现重复引用和突发请求。请勿在共享网关上运行压力测试。

## 封账查询和看板首屏

在未配置数据库预汇总的 PostgreSQL 分析库中，完整的两周封账批次支持一次读取、按日汇总。不同图表可以复用同一份日汇总。合计、均值和比例按总收款和总笔数重新计算。启用前必须保证已完成批次内容不可修改，补数须发布新批次号。

- 命中条件是内置销售模型及指标，完整批次，适用的日期、区域、渠道和收退款类型维度，可选区域和渠道筛选。已授权输入按日期、区域、渠道和交易类型最多 1,024 组。只合并同一用户、同一授权、同一模型定义、同一批次及相同过滤条件的数据。进程最多保留 64 份，每份最多复用 5 分钟。访问前后仍校验权限和批次。
- 仅查三天等更短窗口、自定义指标和其他模型按原有查询计划执行。指标试算、分解和「核对源数据」不使用新缓存。预汇总视图已启用时优先使用该视图。需要对照时可设 `DATAAGENT_LEDGER_WINDOW=false`，重建应用容器。它只关闭日汇总复用，单次结果仍按已完成批次和授权缓存。
- 在「运行管理」查看进程的结果缓存命中次数、日汇总保留批数、读取明细次数及复用次数。两个计数分别描述最终结果和中间日汇总，不能相加作为请求总量。
- 首次加载的基准测试可以分别运行 `python tests/board_load.py overview` 和 `python tests/board_load.py returns`。每次都会创建隔离项目和 100 万笔合成事件，20 个独立 Chromium 会话在空白页就绪后并发打开看板链接，测到数字和图表可见再等待两帧。耗时包含网页加载，不含登录凭据输入。无数据库预汇总时检查 60 个组件请求只为 20 个账号各读取一遍明细，账号间不能复用。加 `--rollup` 使用预汇总视图。
