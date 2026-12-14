# 十个 BI 平台的设计对照与选型实验

[返回实现方案](README.md) · [Quick BI 详细笔记](research.md) · 2026-12-14

选取十个平台，分别研究它们解决得较清楚的问题。另看 dbt MetricFlow 的多表计算规则。依据为官方使用说明、设计指南与功能清单，未进行同环境性能测试。表里没有提到的一项能力，不能据此判断该产品缺失。不同版本、云和内网形态的功能需要按候选部署包确认。

## 1. 同一场经营例会需要的十种能力

假设周一经营会上，总经理看到净销售额下降，区域经理要核对自己负责的订单，分析师要解释差额并把看板留给下周。用这一场例会检验以下设计。

| 平台及直接证据 | 文档中值得借鉴的行为 | 决定采用的设计 | 要防的误用 |
| --- | --- | --- | --- |
| [Power BI 已验证答案](https://learn.microsoft.com/en-us/power-bi/create-reports/copilot-prepare-data-ai-verified-answers) · [行级安全](https://learn.microsoft.com/power-bi/service-admin-rls) | 常见问法可命中审核过的图表与筛选。工作区中不同角色适用行级安全的范围不同 | 维护审核过的问题、查询定义和图形，先匹配再生成。专门用经理、作者、管理员三种身份验收 | 不能复用审批人看到的数字，也不能用管理员跑通来证明普通用户隔离正确 |
| [Tableau Pulse](https://help.tableau.com/current/online/en-us/pulse_create_metrics.htm) · [筛选动作](https://help.tableau.com/current/pro/desktop/en-us/actions_filter.htm) | 一个指标定义可衍生出许多时间和过滤组合，用户可以关注具体组合。图间可传递指定字段 | 公式、个人关注和看板交互分开存。单击华东只更新绑定区域维度的图 | 每位经理复制一份“销售额”公式会产生口径漂移 |
| [Looker 多表关联](https://docs.cloud.google.com/looker/docs/working-with-joins) · [Explore 数据智能体](https://docs.cloud.google.com/looker/docs/conversational-analytics-looker-data-agents) | 关联计算依赖唯一非空主键和正确的关系。Explore 智能体可参考人工验证过的问题与查询对 | 发布时检查事实粒度和键，维护可执行的标准问题。多表能力从明确的多对一开始 | 相同金额的两笔订单不能靠按金额去重消除重复。已验证查询的适用入口也有边界 |
| [ThoughtSpot Spotter 辅导流程](https://docs.thoughtspot.com/cloud/26.11.0.cl/spotter-coaching-steps) | 按目标角色和常见问题分组，提供参考问法，再用留出的问法和早期用户验证 | 产品经理维护问题分组，数据负责人签标准答案，测试独立保管盲测题 | 只背演示问题会高估可用性，用户点赞也不能直接发布新公式 |
| [Qlik Sense 关联选择](https://help.qlik.com/en-US/sense/May2025/Subsystems/Hub/Content/Sense_Hub/Selections/associative-selection-model.htm) | 用户能分辨已选、可选、备选与被其他条件排除的值 | 先做显式条件栏、过滤来源、撤销和空结果解释。后续在授权范围计算可选值 | 无权限的渠道连名称及数量都不提示。首版不建设全量关联计算引擎 |
| [FineBI 分析主题](https://help.fanruan.com/finebi6.X/doc-view-1888.html) · [开发管理规范](https://help.fanruan.com/finebi6.X/doc-view-2419.html) | 一个分析容器组织数据、组件、仪表板、血缘和版本。公共资源需要有人维护 | 团队项目容纳制作过程，公共指标须有负责人、变更记录和下游清单 | 草稿改动不直接覆盖已发布的经营看板 |
| [DataEase 官方功能表](https://dataease.io/features.html) | 区分仪表板、固定尺寸大屏和模板，部分行列授权及嵌入能力标为 X-Pack | 首版优先自适应经营看板。需要指挥屏时单独验证大屏渲染、断网依赖和版本权益 | 不能把功能清单直接当作目标社区发行包的验收清单 |
| [Apache Superset 嵌入](https://superset.apache.org/user-docs/using-superset/embedding/) · [安全配置](https://superset.apache.org/admin-docs/security/) | 嵌入使用后端获取的访客令牌，有看板资源边界。应用自身的检查不能替代数据库权限 | 作为可嵌入看板候选。账户映射和授权由服务端处理，数据源另设只读视图 | 访客嵌入通过不代表编辑器、临时查询和多租户隔离通过 |
| [Metabase 指标](https://www.metabase.com/docs/latest/data-modeling/semantic-layer/metrics) · [行列权限](https://www.metabase.com/docs/latest/permissions/row-and-column-security) | 指标包含来源、计算和可分析维度。行列限制与原生查询、多组权限及订阅方式相互影响 | 业务用户用字段选择器自助分析，另测多角色叠加。订阅渠道单独设准入条件 | 只限制图表字段，遗漏原生查询和转发，会让不同入口的访问范围不一致 |
| [Quick BI 主题](https://help.aliyun.com/zh/quick-bi/user-guide/analysis-of-theme-management) · [任务](https://help.aliyun.com/zh/quick-bi/user-guide/new-analysis-task) · [作品](https://help.aliyun.com/zh/quick-bi/user-guide/manage-my-analysis) | 用主题限定对话所用数据和规则，分析过程可转成作品，作品可分享和更新 | 让同一查询定义在对话、探索、看板里流转。先落地结构化结果，再扩展自由画布 | 把聊天记录直接转成静态图片会丢掉筛选条件、数据来源和下周的可刷新能力 |

## 2. 当不同平台的思路不一样时，如何决定

### “主题”应该是一套分析规则，还是团队的工作目录？

[FineBI](https://help.fanruan.com/finebi6.X/doc-view-1888.html)强调多人制作与资产组织，[Quick BI](https://help.aliyun.com/zh/quick-bi/user-guide/analysis-of-theme-management)强调控制特定场景的分析上下文。拆成两个对象。项目决定谁可以协作，主题决定本次能选用哪些指标、知识和维度。一个区域项目可以使用销售和回款两个主题，加入项目不能自动读取两套数据。首版只开一个项目和一个主题，保留独立编号。

### “华东上周净额”应该是新指标、标准问法，还是个人订阅？

沿用 [Tableau Pulse](https://help.tableau.com/current/online/en-us/pulse_create_metrics.htm) 的定义与实例区分。净额只发布一次。华东和上周是参数。经审核的“上周净额多少”绑定一个可执行的参数模板，个人关注保存区域、相对日期和展示方式。[Power BI](https://learn.microsoft.com/en-us/power-bi/create-reports/copilot-prepare-data-ai-verified-answers) 侧重返回经过验证的视觉结果，[Looker](https://docs.cloud.google.com/looker/docs/conversational-analytics-looker-data-agents) 的问题与查询对还可帮助分析请求映射。分别实现高频模板直达与开放问题参考，并记录实际命中方式。

### 需要新复制一份数据吗？

[Power BI 连接模式指南](https://learn.microsoft.com/en-us/power-bi/connect-data/desktop-directquery-about)倾向先考虑导入，并说明直连场景下的并发与刷新取舍。[Quick BI 抽取说明](https://help.aliyun.com/zh/document_detail/698293.html)也区分了加速副本。试点假定已经有只读分析视图，先直查这张视图以减少同步链路。若只有生产交易库，先由数据团队建设分析副本。若固定看板持续超时，用同一批问题比较索引、预聚合、列式副本三种方案，将新鲜度和运维成本一起计入。

### 自研到什么程度？

[Looker](https://docs.cloud.google.com/looker/docs/working-with-joins)展示了如何在多表连接导致行数膨胀时保护聚合结果。[dbt MetricFlow](https://docs.getdbt.com/docs/build/join-logic)通过实体和关系约束连接路径。首版限制为单一事实视图，保留语义查询接口。进入多事实阶段，用订单、订单行、退款三表对照验证现有语义引擎与自研编译器。若企业已有受控语义服务，接入其指标定义和查询接口，避免维护两份公式。

## 3. 十个工作日的选型实验

把“指标与权限归谁管”和“看板由谁渲染”分成两个决策。第一项建议由企业控制。第二项用试验决定，避免提前投入完整报表设计器。

| 候选路径 | 在相同数据上做什么 | 通过后怎么用 |
| --- | --- | --- |
| A 轻量自建 | BI 查询接口加 Vue 图表，做净额卡、趋势、区域、渠道、明细汇总表和筛选 | 作为成本和正确性基准。交互需求简单且可用时优先 |
| B 复用看板 | 默认选 Superset 验证嵌入。已有 DataEase 或其他引擎时优先实测存量引擎。按授权视图或受控查询接口取数 | 如果能复用存量内容且权限、口径一致，采用外部渲染适配器。不能做到按人隔离时，仅评估独立发布的固定汇总 |
| C 商业套件 | 在有授权的试用环境，用 Power BI、FineBI、Quick BI 等已有候选中的一个验证完整制作与消费流程 | 若已有大量兼容资产、内网与身份约束都通过，可采购整套，把开发聚焦在门户和数据接入。无试用环境则记录待验证 |

**统一试验包。** 同一冻结批次，两名区域经理、一名跨区负责人、一名无权用户、一名只有管理权的用户。两张看板分别用于经营概览与区域复盘。用同样的题目验证“上周净额”“换成渠道”“华东为什么下降”“同一张看板分享给华北”“撤销权限后再打开”。再加入同额订单、多笔退款、跨周退款和缺失渠道。

**先判准入。** 任一越权、重复汇总、未经许可的数据外发或无法满足确认后的部署硬约束，当前版本不得进入生产候选。每项保留结果、日志、批次号和版本信息。缺证据标为待测，不能填成通过。

**再比较成本和体验。** 通过准入的方案按 1 至 5 分打分，建议权重为自助分析完成率 25%、问数可信度 25%、集成与运维 20%、三年总成本 20%、迁移可逆性 10%。各项得分除以 5 后加权。5 分要求业务人员独立完成或有实测成本优势，3 分需要人工辅助或适配，1 分严重依赖开发或额外采购。没有可比报价时不公布总排名。

**三年总成本**计入一次性建设迁移、三年许可与维保、算力存储、模型调用和人员投入。分别按当前人数与三倍人数估算，标明内网版、嵌入、导出、并发、生产与灾备的计费口径。现有基础设施仅计增量成本。

第 1～2 天确定数据、口径、角色和版本。第 3～6 天完成 A 与一个可用候选的同题实现。第 7～8 天交换身份、撤权、断开模型并对账。第 9～10 天让业务人员独立操作并形成决策记录。缺少环境时只提交已验证项，不把预期当成实测收益。
