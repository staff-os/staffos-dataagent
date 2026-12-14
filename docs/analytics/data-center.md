# 数据中心 · 0.3

销售周报、数据源、数据集和数据权限共用一个工作台。权限来自 StaffOS 会话，平台决定可以执行什么操作，DataAgent 进一步限制可以看哪些数据。内存演示只用于本机，容器重启后新建的定义会丢失。

## 部署与升级

1. 继续使用[接入指南](integration.md)中的只读销售分析库。在项目根目录创建权限为 0600 的 `.env.metadata`，分别设置两个独立随机值 `POSTGRES_PASSWORD` 和 `METADATA_PASSWORD`。前者仅供独立 PostgreSQL 初始化，后者用于 bi_metadata 账号。
2. 按[环境模板](../../deploy/staffos.env.example)把三项 DATAAGENT_META_* 填进 `.env.staffos`。其中 DATAAGENT_META_PASSWORD 与上一步 METADATA_PASSWORD 相同。初次启动由 [metadata.sql](../../deploy/metadata.sql) 初始化 bi schema，以后由 Flyway 升级。编排不暴露元数据库端口。备份时单独保存 metadata 卷或逻辑转储。已有数据库轮换密码需同步修改数据库角色和应用密钥。
3. 选配外部数据源时将[连接示例](../../deploy/connections.example.json)复制到根目录 `.connections.json`，限制为应用进程只读。在原有 Compose 参数后加 `-f deploy/connections.yaml`。仅管理员在服务器填写租户、连接键、引擎、schema、视图白名单、JDBC 地址与只读凭据。支持 MYSQL 和 POSTGRESQL，后者使用 jdbc:postgresql:// 地址。限制容器出站网络，配置证书校验，账号只允许查询登记的视图。不要把已使用的连接键重新指向其他业务表，改用新键并重新发布、授权。
4. 编排检查与启动后，先预演再同步当前构建内的产品清单。原角色模板不自动获得数据中心权限。浏览需要 analytics:data:read，明细另需 analytics:data:preview。编辑需 analytics:data:manage，授权需 analytics:access:manage，两项管理操作还要求账号在初始化授权文件中登记。登录、产品、目录、查询或周报许可仍须通过原校验。

## 发布与授权

- 管理员在「数据源」选择连接引用，检查连接后保存业务名称。已被数据集引用的连接不能删除或改绑。销售分析库和内置销售入账流水由服务端管理。
- 在「数据集」选择视图、勾选允许展示的字段、填写业务名称，设置时间、维度、度量或标识。每个视图必须含 tenant_id、region 和 channel，按当前会话租户、授权区域和渠道过滤。字段使用简单英文标识符，禁止请求提交 SQL。连接应只登记已脱敏的视图。
- 草稿仅管理人员可见。发布生成新版本，旧版本的明细授权自动失效。在「数据权限」按 StaffOS 编号授权用户或主组织，明细需显式选择数据集版本，同时具备全部销售指标、两个分组和预览权限。预览最多 20 行，每格最多 200 个字符。销售周报额外校验入账批次和状态，明细预览可包含批次内未成功的记录。
- 初始化文件中的账号优先，无法在页面覆盖。其他账号先查个人策略，再查主组织策略。个人停用后不会回退到组织授权。没有匹配策略时禁止访问。数据授权不能代替平台功能授权。管理员只能分配其自身拥有的范围，需核对租户内的实际 StaffOS 编号。
- 修改携带 revision，新增为 0。并发冲突返回 409。资产和变更快照在同一元数据事务中保存。授权和连接配置分开维护，凭据不随资产返回。

## 验证

`python tests/integration.py` 覆盖独立 PostgreSQL 库、额外只读连接、视图白名单、版本冲突、授权继承和撤权。浏览器回归覆盖检查连接、发布和预览。MySQL 可在有 Docker、JDK 17 和 Python 的 Linux 测试机运行以下命令，使用临时内部网络和合成订单。

```sh
mkdir -p target/probe
(cd target/probe && jar xf ../staffos-dataagent.jar BOOT-INF/lib)
javac -encoding UTF-8 -cp 'target/classes:target/probe/BOOT-INF/lib/*' -d target/probe tests/MySqlProbe.java
python3 tests/mysql_probe.py target/staffos-dataagent.jar target/probe/io/staffos/dataagent/MySqlProbe.class
```
