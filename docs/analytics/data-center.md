# 数据中心

工作台提供 Excel、CSV、MySQL、PostgreSQL、Hive 和 ClickHouse 数据连接、单表、同库与跨源关联建模和数据权限。平台决定可执行的操作，DataAgent 进一步限制可读的数据。内存演示只用于本机，容器重启后新建的定义会丢失。后续建模功能见[实施计划](connections-modeling-plan.md)。

## 部署与升级

1. 继续使用[接入指南](integration.md)中的只读销售分析库。在项目根目录创建权限为 0600 的 `.env.metadata`，分别设置两个独立随机值 `POSTGRES_PASSWORD` 和 `METADATA_PASSWORD`。前者仅供独立 PostgreSQL 初始化，后者用于 bi_metadata 账号。
2. 按[环境模板](../../deploy/staffos.env.example)把三项 DATAAGENT_META_* 填进 `.env.staffos`。其中 DATAAGENT_META_PASSWORD 与上一步 METADATA_PASSWORD 相同。初次启动由 [metadata.sql](../../deploy/metadata.sql) 初始化 bi schema，以后由 Flyway 升级。编排不暴露元数据库端口。备份时单独保存 metadata 卷或逻辑转储。已有数据库轮换密码需同步修改数据库角色和应用密钥。
3. 选配外部数据库时，参照[连接示例](../../deploy/connections.example.json)编写仅应用进程可读的 `.connections.json`，仅填实际需要的登记项。在原有 Compose 参数后加 `-f deploy/connections.yaml`。管理员在服务器填写租户、连接键、引擎、schema、视图白名单、JDBC 地址与只读凭据。限制容器出站网络，由来源库账号及服务端资源策略限制读取范围和查询成本。变更业务来源时使用新的连接键并重新发布、授权。
4. 编排检查与启动后，先预演再同步当前构建内的产品清单。浏览需要 `analytics:data:read`，明细另需 `analytics:data:preview`。编辑、发布、授权分别需要 `analytics:data:manage`、`analytics:data:publish`、`analytics:access:manage`，同时要求账号在初始化授权文件中登记。登录、产品、目录、查询或周报许可仍须通过原校验。

## 支持的来源

| 分组 | 类型 | 接入方式 |
| --- | --- | --- |
| 文本类数据源 | Excel、CSV | Excel 支持 `.xlsx` 并按工作表序号选择，CSV 使用逗号分隔的 UTF-8 文本，支持 BOM、引号和引号内换行。 |
| 关系型数据库 | MySQL、PostgreSQL | 选择运维登记的只读连接，使用 JDBC 视图。 |
| SQL on Hadoop | Hive | 使用远程 HiveServer2 和 `jdbc:hive2://` 地址，以服务端授权和查询资源策略为准。[HiveServer2 JDBC 手册](https://hive.apache.org/docs/latest/user/hiveserver2-clients/) |
| OLAP 数据库 | ClickHouse | 使用 HTTP/HTTPS JDBC 和服务器上的只读用户。为该用户配置执行时间、内存和访问范围。账号仅获视图 SELECT 时，由数据侧提供具备所需底表读取权限的定义者视图。[ClickHouse JDBC 手册](https://clickhouse.com/docs/integrations/language-clients/java/jdbc) [ClickHouse 视图授权说明](https://clickhouse.com/blog/clickhouse-as-a-streaming-http-api) |

### 启用文件导入

本机演示使用独立临时文件。StaffOS 模式在部署端为 UID 10001 准备独立、可写且受控的目录，配置 `DATAAGENT_FILES_DIRECTORY`，然后叠加 `-f deploy/file-sources.yaml`。备份时同时保留此目录和独立元数据库，恢复时使用同一批备份。导入账号须同时具有管理权限与 `analytics:data:import`。

在「数据连接」选择 Excel 或 CSV，上传文件，填写连接名称，并从本人可用范围内选择文件所属区域和渠道。系统把整份文件归入这些范围，租户由 StaffOS 会话确定。首行使用唯一的列标题，标题中的空格和中文可以保留。导入按数值、ISO 日期和文本识别列类型，混合类型保留为文本，Excel 公式单元格需要先转为值。单个文件最大 2 MiB、48 列、10,000 条、单格 512 字符。每次上传生成独立的只读快照和连接。更新来源时新建连接，选择新来源后提交模型新版本，已有模型版本仍绑定原快照。只有无模型引用的连接才能删除。

### 在页面配置数据库

打开「数据连接 → 新增数据连接」，选择 MySQL、PostgreSQL、Hive 或 ClickHouse，然后选择「直接填写」。填写数据库地址、端口、库名、用户名和密码。PostgreSQL 还需填写 Schema，默认 `public`。需要数据库加密传输时勾选「启用 TLS」，使用受应用信任的服务器证书。[Quick BI 自建 MySQL 数据源配置](https://help.aliyun.com/zh/quick-bi/user-guide/user-created-data-source-mysql)

先点击「测试连接」。在「授权视图」填写供模型使用的视图名，多个名称用逗号或换行分开，再点击「保存数据连接」。保存前会检查只读账号能否读取这些视图及必需的权限字段。重新编辑时密码留空可继续使用已保存的凭据。更换地址、库、登录账号或 TLS 设置时需要重新填写密码。已有模型引用时可以更新凭据，修改关联目标或视图范围需要新建连接并迁移模型。

部署时叠加 `deploy/direct-connections.yaml`。`DATAAGENT_DIRECT_TARGETS` 使用逗号分隔的 `引擎@主机:端口/数据库`，只填写允许分析服务直连的独立数据源。`DATAAGENT_DIRECT_KEY_PATH` 指向包含 32 字节随机密钥的十六进制文件，应用以只读方式挂载。密码加密后保存在 DataAgent 元数据库，详情和变更历史不返回密码。备份时另行保管密钥文件。已有配置文件登记的连接仍可在「选择已登记连接」中使用。

## 发布与授权

- 在「数据连接」选择运维登记的连接，测试后保存名称和用途。打开连接详情可查看授权视图的字段、相关模型以及检查和变更记录。从选中的视图可以直接新建数据模型。数据样本需通过已发布模型并校验明细权限。停用连接会暂停相关模型取数，恢复后按现有授权重新计算。已有草稿或可执行模型引用的连接无法删除或改绑。
- 在「数据模型」选择一个视图，填写业务名称和每行代表的含义，再设置选用字段、业务名与字段角色。数据库视图须提供整数 `tenant_id` 和文本 `region`、`channel`。文件连接由服务端生成这三列。取数按当前会话租户、授权区域和渠道过滤，查询语句由服务端生成。
- 保存草稿后提交复核。StaffOS 模式中由另一位具备发布权限的登记账号批准。为方便复现，本机合成数据演示允许同一会话提交和批准。发布生成不可改写的定义，新版本从未授权状态开始。旧版本只要保持启用、当前授权有效且来源可用，就能继续支撑原指标与作品。可以在「检查与发布」选择版本停用。已有模型定义和版本号在首次升级后继续有效，首次后续发布时保存旧版原定义作为可执行快照。
- 在「数据权限」按 StaffOS 编号授权用户或主组织。新发布版本逐个选择可用字段，范围仍受授权区域和渠道限制。存量明细授权沿用原有规则，需要全部销售指标、两个分组和预览权限。预览最多 20 行，每格最多 200 个字符。按字段的授权同样用于质量统计、筛选、分组和指标依赖。销售周报额外校验入账批次和状态，明细预览可包含批次内未成功的记录。
- 初始化文件中的账号优先，无法在页面覆盖。其他账号先查个人策略，再查主组织策略。个人停用后不会回退到组织授权。没有匹配策略时禁止访问。数据授权不能代替平台功能授权。管理员只能分配其自身拥有的范围，需核对租户内的实际 StaffOS 编号。
- 修改携带 revision，新增为 0。并发冲突返回 409。资产和变更快照在同一元数据事务中保存。授权和连接配置分开维护，凭据不随资产返回。

### 跨源关联

在「数据模型」选择主连接，再从「关联数据源」选另一连接。比如 PostgreSQL 订单按商品编号补齐 CSV 商品分类。两个键需要同属文本、精确数字或日期类型。前导零有意义的编号请保留文本。左关联保留无匹配订单，内关联会排除它们。先看匹配率、空键数和行数，再选分类字段，复核时用同一范围核对金额。别对从商品表复制到每笔订单的库存值直接求和。

首张维表选择另一个连接，随后可通过「添加维表」选择最多三张新维表。每张维表独立配置主键、匹配字段、关联方式及输出列。所有关系直接连接同一主表。匹配率按所有维表均命中计，内关联条件共同决定最终行数。

「发现关联」核对两端当前可见的前 1,000 行，最多 24 个兼容字段，优先标识列。界面展示样本命中数、重复数和同名提示。相同名称不能保证业务含义相同，采纳后还须核对全量预览与金额。不会把样本键值发送给模型。抽样顺序由源端决定。

每次预览和运行分别按租户、区域与渠道筛选，按需读取关联键与选定字段，分批落到独立临时库并为维表建立唯一索引。单表上限 100 万行，每次请求估算 512 MiB 输入，同时最多两个请求，结束清理临时目录。需要预留临时盘空间，驱动缓冲与索引也会占用资源。复核和提交检查租户内右键唯一性，运行时再校验可见行。任何一端停用都会阻断读数，使用中的连接不能删除或改绑。模型发布和列授权沿用数据集版本流程。

支持一张事实表和一至四张维表的多对一等值关联，不开放内置周报账本。两个连接无分布式一致性快照，需要严格对账时应先在源端固定批次。大表请先在数仓聚合。隔离用例以 10 万行 PostgreSQL 事实表和两张 CSV 维表核对 5,000,050,000 分总额，另用 PostgreSQL 和 CSV 核对 3 行订单、2 个分类及关联源停用恢复。

### 物化加速

在数据模型页选一份已发布的非账本模型，展开详情点击「构建快照」。需要 `data:read`、`data:preview`、`data:accelerate` 和文件存储目录。构建会读取本人可见的模型输出，分批写到 BI 独立文件目录下的 H2 宽表，最多为四个时间和维度字段建索引，统计行数、文件大小、索引和耗时。构建时保留权限列、时间与维度，组合数不超过 16,384、分组字段不超过 10、度量不超过 12 时生成求和汇总表。仅全部基础运算为 SUM 时选用该汇总表，其他查询读物化宽表。重复查询按账号、权限、指标定义与物化批次复用最多 5 分钟的结果，刷新后不会复用旧批次。来源检查、关联预览与质量统计始终直查。已封账的内置销售库继续使用批次和预汇总。

快照有效一小时。上游业务值变化不会触发自动刷新，需要最新结果时点击「刷新快照」或「清除快照」。在同一实例内完整写入后才原子切换。刷新失败保留原有效快照。查询批次标注物化时间和版本，同一作品需要兼容批次。来源被停用或改版、权限范围或字段版本变化会让原分区失效，跨用户不能复用。文件过期后查询回到源表；下次构建时回收过期文件。重建不依赖备份旧快照。

此版本使用单实例单并发构建，沿用跨源行数和输入预算。先在进程专用的临时子目录写宽表和索引，关闭后顺序复制到持久卷，再校验来源并原子切换。文件总量超过 8 GiB 或持久卷、临时目录任一剩余空间低于 1 GiB 时拒绝启动新构建。临时目录与持久卷都必须有足够空间容纳整份快照。目录中有真实数据，需按源库等级保护文件和备份。未配置文件目录时不展示加速操作。跨实例多写、增量刷新与自动调度尚未支持。

### 同库多表建模

1. 在「数据模型」新建或编辑，选择数据库连接和主视图。从同一条连接的白名单选择一张关联视图。
2. 选择关联方式和两端用于相等匹配的字段。两端字段类型须一致，字段名可以不同。例如主视图的 `product_id` 可以关联商品视图的 `sku_id`。左关联保留主视图记录，未匹配记录的关联字段显示为空。内关联保留成功匹配的记录。
3. 选用需要公开的主视图和关联视图字段。点击「预览关联结果」核对本人授权范围内的主视图行数、结果行数、未匹配数和空键数，并查看最多 20 条样本。预览需要编辑和明细权限。
4. 填写每行代表的含义，提交另一位发布人员复核。发布后可选择关联字段分组、筛选或建指标。编辑关联后重新发布会生成新版本，旧版指标仍绑定原定义。

两张视图都要提供权限字段。系统先分别筛选两端的租户、区域和渠道，再按租户及用户选择的字段关联。同一租户中关联视图的匹配键需要唯一，以免重复累计主视图金额。重复键会阻止提交和批准，已发布模型遇到其可读范围内的重复键也会停止取数。Excel 和 CSV 快照继续按单表建模。

## 接口

| 操作 | 接口 |
| --- | --- |
| 浏览连接、模型和可见版本 | `GET /data`。模型字段投影按 `模型ID@版本` 提供，草稿要求编辑或发布权限。 |
| 检查连接、看授权视图、编辑模型 | `POST /data/manage`。连接检查用 `test`，连接详情用 `connection`，查看视图字段用 `inspect`，模型保存和提交分别用 `save` 和 `submit`。关联草稿预览用 `previewJoin`，传入 `dataset` 定义并返回行数和样本。 |
| 在页面配置数据库 | `POST /data/manage` 的 `testDirect` 和 `saveDirect` 接收 `direct.settings` 及仅写入的 `direct.password`。测试可先不选视图，保存至少选择一个视图。 |
| 导入 Excel 或 CSV | `POST /data/import` 接收 multipart 表单，包含 `file`、`name`、`engine`、`region`、`channel`，Excel 可指定 `sheet`。 |
| 复核与停用 | `POST /data/publish`。用 `impact` 查询已记录的依赖数量，`approve` 发布，`reject` 退回，`retire` 停用指定版本。审批取服务端已提交的草稿。 |
| 授权与读数 | `POST /data/access` 的 `policy.modelFields` 按 `模型ID@版本` 列出字段。预览和质量检查分别走 `POST /data/preview`、`POST /data/profile`。 |

## 逐视图检查已保存的连接

进入「数据接入与建模 → 数据连接」，按名称、类型或状态缩小范围，点击「检查筛选结果」。系统按点击时的名单逐个检查，跳过停用项。可停止后续检查或重试本轮失败项。查看结果时展开连接，可核对已检查的授权视图、字段数、耗时和失败原因。数据库不可达时停止该连接的后续探测。连接详情保留检查记录。列表时间代表当前修订最近一次检查，未检查不能视为正常。

每次调用 `POST /data/manage` 的 `diagnose` 动作只提交连接 ID 和修订号。需要 data:read 与数据管理权限，服务端从租户目录读取绑定，不接受临时地址、密码和视图。新旧修订冲突时刷新后重试。巡检只验证已登记视图与字段可读性，数据质量需另在数据模型中核对。

## 验证

`python tests/integration.py --rollup --large` 会将合成订单增加至 30 万行，对账 45,000,150,000 分，并检查刷新后读取的新批次。

`python tests/integration.py` 覆盖独立 PostgreSQL 库、只读连接、视图白名单、双人复核、版本冲突、按字段授权、旧看板取数、停用和撤权。关联用例核对两种关联方式的明细数和分类金额，并覆盖跨租户同键、同库白名单、类型不一致和重复键阻断。浏览器回归覆盖连接检查、选表建模、发布、预览和 CSV 上传。MySQL、Hive 和 ClickHouse 探针在装有 Docker、JDK 17 和 Python 的 Linux 测试机运行，使用临时私网和合成订单。

```sh
mkdir -p target/probe
(cd target/probe && jar xf ../staffos-dataagent.jar BOOT-INF/lib)
javac -encoding UTF-8 -cp 'target/classes:target/probe/BOOT-INF/lib/*' -d target/probe tests/MySqlProbe.java
python3 tests/mysql_probe.py target/staffos-dataagent.jar target/probe/io/staffos/dataagent/MySqlProbe.class
javac -encoding UTF-8 -cp 'target/classes:target/probe/BOOT-INF/lib/*' -d target/probe tests/JdbcSourceProbe.java
python3 tests/jdbc_source_probe.py HIVE target/staffos-dataagent.jar target/probe/io/staffos/dataagent/JdbcSourceProbe.class
python3 tests/jdbc_source_probe.py CLICKHOUSE target/staffos-dataagent.jar target/probe/io/staffos/dataagent/JdbcSourceProbe.class
```
