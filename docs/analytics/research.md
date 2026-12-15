# Quick BI AIPro 调研与产品取舍

[返回实现方案](README.md) · 2026-12-14 · 根据阿里云中文帮助中心公开文档整理

调研围绕三个问题展开。业务人员能否拿到可信数字，分析师能否把一次回答变成可刷新的作品，管理员能否控制每次访问。以下记录公开的产品行为及由此做出的设计选择。没有登录付费环境实测，也没有依据界面推断阿里云的模型、存储或调度实现。

**从入门流程提炼需求。** [Quick BI AIPro 入门说明](https://help.aliyun.com/zh/quick-bi/getting-started/quick-bi-aipro-getting-started-guide)分别介绍组织配置和个人使用。DataAgent 将其中的准备工作按需要放进一次分析。已有图表可直接追问，缺数据才选来源，口径冲突才澄清，反复使用才保存为作品。角色用于鉴权和复核，页面围绕当前问题组织。具体取舍见[分析任务设计](analysis-task.md)。

## 1. 从一个问题反推需要的能力

[AIPro 总览](https://help.aliyun.com/zh/quick-bi/user-guide/quick-bi-aipro-overview)把个人工作区与企业广场放在同一产品里。管理员先把分散的数据整理为可供分析的业务对象，业务人员再从问题出发，把结果留在个人空间或交给同事使用。两者之间最有价值的连接是**可以再次执行的分析定义**。只保存聊天文本，换一天或换一个人就很难得到可信的更新。

| 用户动作 | 文档证据与限制 | StaffOS 的取舍 |
| --- | --- | --- |
| “上周净销售额多少？” | [新建分析任务](https://help.aliyun.com/zh/quick-bi/user-guide/new-analysis-task)区分标准和极速。极速先选数据，仅做问答。标准可组合技能和工具。[模型管理](https://help.aliyun.com/zh/quick-bi/user-guide/model-management)能按模式限定模型 | 首版一个入口。取数走短流程，追问变化时增加受限分组查询。用编辑框展示已识别的条件，用户能直接纠正 |
| “把这张图按渠道展开” | [仪表板 AIPro](https://help.aliyun.com/zh/quick-bi/user-guide/using-the-dashboard-aipro)依赖看板启用及查看权限。[选用仪表板](https://help.aliyun.com/zh/quick-bi/user-guide/new-analysis-task)只能利用板上已呈现的信息 | 从图表带入过滤条件和来源。跨出原图的分析范围要重新检查数据集和维度权限 |
| “哪块业务拉低了结果？” | [洞察分析](https://help.aliyun.com/zh/quick-bi/user-guide/insight-analysis)区分归因、异常与预测。[指标洞察](https://help.aliyun.com/zh/quick-bi/user-guide/attribution-analysis)另列维度交叉、相关性和因子等方法 | 首版只算可加指标在单一维度上的差额。业务原因留作待核实假设。第二阶段再做因子拆解 |
| “把两次结果放一起看” | [会话与画布](https://help.aliyun.com/zh/quick-bi/user-guide/new-analysis-task)支持整理产物、组合和追问 | 首版能勾选结果加入看板并回到原问题。后续再做自由画布与多分支探索，节点保存来源和版本 |
| “每周都看这份分析” | [可视化报表](https://help.aliyun.com/zh/quick-bi/user-guide/visualized-report)支持更新和交互，[文档报告](https://help.aliyun.com/zh/quick-bi/user-guide/document-report)可编辑并更新引用数据 | 分离布局、查询定义、运行结果。图表按需重算，报告保留签发时点。刷新另存新版，提示复核手写结论 |
| “发给经理” | [我的分析](https://help.aliyun.com/zh/quick-bi/user-guide/manage-my-analysis)分别管理查看、导出和编辑。[订阅任务](https://help.aliyun.com/zh/quick-bi/user-guide/my-subscriptions)有执行历史，交付形式包含预览、截图、附件 | 优先站内受控链接。发送前逐人检查，打开后按本人权限重算。附件导出另行审批 |
| “让其他部门也能找到” | [作品广场](https://help.aliyun.com/zh/quick-bi/user-guide/add-from-works-square)的上架与协同授权独立，下架后原授权可以保留。[广场管理](https://help.aliyun.com/zh/quick-bi/user-guide/works-management)提供强制下架和重新上架审批 | 在管理端区分撤展、撤权、紧急停用。撤展只影响发现，紧急停用还要阻断直达与未来任务 |

## 2. 管理端决定问数能否稳定复用

| 领域 | 公开能力 | 实现启示与验收反例 |
| --- | --- | --- |
| 数据准备 | [数据管理](https://help.aliyun.com/zh/quick-bi/user-guide/data-management)与[我的数据](https://help.aliyun.com/zh/quick-bi/user-guide/manage-my-data)覆盖表组合、文件、API 和文档。[关系模型原理](https://help.aliyun.com/zh/quick-bi/user-guide/how-does-the-relational-model-work)给出多表计算重复计数案例 | 先接一张数据负责人认证的视图，写明每行代表什么。同一订单含多种商品时，订单金额不能被重复相加 |
| 性能 | [数据集加速说明](https://help.aliyun.com/zh/document_detail/698293.html)描述把数据抽取到加速引擎 | 查询结果缓存和仓库副本分别管理。前者看权限和时效，后者还需水位、增量修正、对账及回滚 |
| 语义提取 | [智能语义](https://help.aliyun.com/zh/quick-bi/user-guide/smart-semantic)把材料解析为指标、关系、业务知识和工作指引候选，可核对依据 | 引用源文件和段落，先生成草稿。若两份材料的退款规则冲突，交由负责人裁定，不能靠文档相似度选公式 |
| 指标体系 | [指标管理](https://help.aliyun.com/zh/quick-bi/user-guide/indicator-management)区分原子、复合、衍生指标，并维护关系、同义词和负责人 | 计算依赖、业务关联分开存。前者用于编译和影响分析，必须无环。后者只供推荐，不会自动变成计算公式 |
| 知识与主题 | [业务知识](https://help.aliyun.com/zh/quick-bi/user-guide/manage-knowledge)用于匹配企业语义。[主题管理](https://help.aliyun.com/zh/quick-bi/user-guide/analysis-of-theme-management)组织数据、指引和扩展。编辑发布中的主题时，旧版本仍可用 | 同一“收入”在签单与财务主题可能含义不同。主题锁定可用口径，跨主题重新选择。知识只能解释已发布指标 |
| 成员入门 | [预配置资产](https://help.aliyun.com/zh/quick-bi/user-guide/preconfigured-data-assets)可按部门投放。[用户权限](https://help.aliyun.com/zh/quick-bi/user-guide/user-seats-and-permissions)说明投放可能同时补齐权限 | 首页仅推荐已授权资产。申请后生效，管理员可预览将增加哪些用户、数据集与数据范围 |
| 数据治理 | [行级权限](https://help.aliyun.com/zh/quick-bi/user-guide/row-level-permissions-2/)提供条件与标签等途径，[列级权限](https://help.aliyun.com/zh/quick-bi/user-guide/configure-column-level-permissions)区分禁看和脱敏 | 数据范围在聚合前生效。隐藏字段不能用作筛选、分组、排序、补全或模型提示 |
| 使用运营 | [任务记录](https://help.aliyun.com/zh/quick-bi/user-guide/operations-management)包含耗时、评价和反馈，[积分管理](https://help.aliyun.com/zh/quick-bi/user-guide/credit-management)按成员控制用量 | 每条差评关联到计划、版本和错误阶段。按查询成本和模型用量分别限额，区分取数慢与生成慢 |
| 扩展 | [技能管理](https://help.aliyun.com/zh/quick-bi/user-guide/skills-management)涉及企业发布和个人上架审核，[连接器](https://help.aliyun.com/zh/quick-bi/user-guide/mcp-management)接外部工具，[自定义图表](https://help.aliyun.com/zh/quick-bi/user-guide/custom-chart-development-guide)涉及代码开发及上传 | 先用内置分析模板和图表白名单。未来每个工具独立授权并记录版本，上传代码不得在门户同源上下文直接执行 |
| 其他入口 | [频道管理](https://help.aliyun.com/zh/quick-bi/user-guide/channel-management/)用于即时通讯，[个人中心](https://help.aliyun.com/zh/quick-bi/user-guide/enterprise)包含偏好及记忆 | 先做企业内网页。以后通过账号绑定接入个人消息，群聊只给私密入口。个人记忆不能覆盖企业指标或权限 |

## 3. 四个最容易误判的边界

1. **能管理主题 ≠ 能读所有数据。** [主题广场](https://help.aliyun.com/zh/quick-bi/user-guide/theme-square)将主题使用申请与数据集申请分开。[主题管理](https://help.aliyun.com/zh/quick-bi/user-guide/analysis-of-theme-management)也支持对特定资源统一授权。首版只启用本人权限模式，管理员配置页面与业务预览使用不同动作。
2. **能看作品 ≠ 可以任意查询底表。** [指标管理](https://help.aliyun.com/zh/quick-bi/user-guide/indicator-management)说明作品查看者可读取作品所含指标数据。自建版采用更严格的动态作品规则，打开时同时检查作品和来源许可。面向无底表权限人群发布固定汇总，需要另建经过审核的汇总数据产品。
3. **公开预览 ≠ 可撤销的数据交付。** [订阅任务](https://help.aliyun.com/zh/quick-bi/user-guide/my-subscriptions)列出公开链接等方式。内网方案不把截图、数字或附件发到群里。接收端已复制的信息无法靠撤销链接收回。
4. **嵌入对话 ≠ 获得完整工作台。** [嵌入管理](https://help.aliyun.com/zh/quick-bi/user-guide/page-embedding)列出保存分析产物、分享对话、添加企业数据或扩展等限制，并说明共用 Ticket 对历史与记忆的影响。采购试点必须验证一人一身份、数据边界、版本许可和内网连通性。

## 4. 选型依据

| 路线 | 最适合的目标 | 立项前要拿到的证据 |
| --- | --- | --- |
| 采购 Quick BI AIPro 并嵌入 | 已有 Quick BI 数据资产，近期只需要在门户中问数 | 实际版本和报价、部署条件、单用户映射、嵌入功能清单、用户撤权实测。按[嵌入限制](https://help.aliyun.com/zh/quick-bi/user-guide/page-embedding)单测保存作品需求 |
| 复用已有报表引擎，补语义与对话 | 已有大量成熟看板，迁移成本高 | 选三张看板，验证能否传递当前用户身份、还原筛选条件、获取可复算的定义并阻断越权访问 |
| 自建独立 analytics 产品 | 需要内网独立交付，对问数、看板和订阅执行同一套权限和指标规则 | 用一个主题先完成对账、权限隔离、门户接入、模型降级四项实验。成本主要在持续治理和报表编辑器 |

以上是从 Quick BI 接入角度列出的三种可能路径。最终选择按[十个平台的同题实验](benchmark.md)判断，比较同一业务范围下的三年成本。公开文档无法给出本企业的实际总成本。

以上按功能做设计对照。不同版本、增值模块、公有云及独立部署的可用范围需分别确认，例如[指标洞察](https://help.aliyun.com/zh/quick-bi/user-guide/attribution-analysis)列出了增值条件，[新建分析任务](https://help.aliyun.com/zh/quick-bi/user-guide/new-analysis-task)标注了实时对话的环境限制。
