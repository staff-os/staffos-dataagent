# DataAgent 运维手册

## 启动与回退

交付包面向 Linux amd64 和支持 !reset 的 Docker Compose。压缩包外的 .sha256 文件校验整个包，解压目录中的 SHA256SUMS 校验每一项。仅在受信任的构建机运行打包脚本。部署包中不含用户配置、凭据或业务数据。

```sh
sha256sum -c StaffOS-DataAgent-1.21.0-linux-amd64.tar.gz.sha256
tar -xzf StaffOS-DataAgent-1.21.0-linux-amd64.tar.gz
cd StaffOS-DataAgent-1.21.0-linux-amd64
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

设置与部署一致的 COMPOSE_FILE 和项目名称，运行 `bash deploy/backup.sh /受控备份目录`。脚本在独立元数据库执行 pg_dump，检查归档目录后生成校验文件。按组织要求加密并限制备份目录访问。库含用户编号、权限、资产定义、历史和运行日志，勿上传公共仓库。分开管理只读分析库和密钥文件的备份。

```sh
export RESTORE_IMAGE=staffos-dataagent-postgres:1.21.0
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
- 线上验收仍需业务部门核实实际指标、历史数据和试点用户授权，定期评估日志与元数据的保留周期，按组织要求归档。
