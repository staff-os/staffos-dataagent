import type { Catalog } from './sales'

export const sections = {
  sources: '数据连接',
  datasets: '数据模型',
  metrics: '指标中心',
  data: '数据目录',
  studio: '深度分析',
  dialog: '智能问数',
  tasks: '继续分析',
  boards: '仪表板',
  reports: '智能报告',
  sales: '销售周报',
  works: '作品',
  spaces: '项目空间',
  todo: '待办',
  access: '数据权限',
  operations: '运行管理',
}
export type Page = keyof typeof sections

// 一个页面只归属一个模块。以页面键定位，保留门户路由与历史链接。
export const modules: { id: string; title: string; icon: string; pages: Page[] }[] = [
  {
    id: 'model',
    title: '数据接入与建模',
    icon: 'M4 6a8 3 0 1 0 16 0a8 3 0 1 0-16 0v12a8 3 0 0 0 16 0V6M4 12a8 3 0 0 0 16 0',
    pages: ['sources', 'datasets'],
  },
  {
    id: 'semantic',
    title: '指标与语义',
    icon: 'M4 5h16M4 12h16M4 19h16M9 2v6M15 9v6M10 16v6',
    pages: ['metrics', 'data'],
  },
  {
    id: 'analysis',
    title: '问数与分析',
    icon: 'M3 16l6-7 4 4 7-9M14 4h6v6M3 21h18',
    pages: ['dialog', 'studio', 'tasks'],
  },
  {
    id: 'visual',
    title: '可视化与报告',
    icon: 'M3 4h8v8H3zM14 4h7v5h-7zM3 15h8v5H3zM14 12h7v8h-7z',
    pages: ['boards', 'reports', 'sales'],
  },
  { id: 'team', title: '作品与协作', icon: 'M3 5h7l3 3h8v12H3zM3 11h18', pages: ['works', 'spaces', 'todo'] },
  {
    id: 'governance',
    title: '数据治理',
    icon: 'M12 2l8 3v7q0 6-8 10-8-4-8-10V5zM8 12l3 3 5-6',
    pages: ['access', 'operations'],
  },
]
export const keywords: Record<Page, string> = {
  sources: '数据源接入 数据库 文件导入 连接检查',
  datasets: '数据集管理 跨源建模 关联 物化 数据质量',
  metrics: '指标语义层 口径 公式 指标树',
  data: '业务知识库 指引 术语',
  studio: '自助式分析 自助分析 业务归因 图表',
  dialog: '大模型问数 自然语言查询 连续追问',
  tasks: '分析历史 分析任务',
  boards: '数据可视化 仪表板设计器 看板 自由画布',
  reports: '智能分析报告 订阅',
  sales: '周报 销售',
  works: '我的作品 保存的分析',
  spaces: '分享 协作',
  todo: '申请 审批 复核',
  access: '企业数据治理 授权 行列权限',
  operations: '企业数据治理 审计 大模型配置',
}

export function visiblePages(info?: Catalog): Record<Page, boolean> {
  return {
    studio: !!info?.studies,
    tasks: !!info?.studies && info.actions.includes('task:read') && info.actions.includes('task:run'),
    works: !!(info?.studies || info?.boards || info?.reports),
    todo: !!(
      info?.actions.includes('request:read') ||
      info?.spaces ||
      info?.reports ||
      info?.manageAccess ||
      info?.studies
    ),
    data: !!info?.dataCenter,
    sales: true,
    dialog: !!info?.dialog,
    boards: !!info?.boards,
    reports: !!info?.reports,
    spaces: !!info?.spaces,
    metrics: !!info?.metricsCenter,
    datasets: !!info?.dataCenter,
    sources: !!info?.manageData,
    access: !!info?.manageAccess,
    operations: !!info?.operations,
  }
}
