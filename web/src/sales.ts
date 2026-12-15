export type Metric = 'NET' | 'PAID' | 'REFUND'
export type Dimension = 'REGION' | 'CHANNEL'
export interface Plan {
  metric: Metric
  groupBy: Dimension
  region: string | null
  channel: string | null
}
interface Snapshot {
  batch: string
  context: string
  previousStart: string
  currentStart: string
  endExclusive: string
}
export interface Catalog {
  organization: boolean
  actions: string[]
  topic: string
  source: 'demo' | 'postgresql'
  planner: 'rules' | 'llm'
  canAsk: boolean
  studies: boolean
  boardEdit: boolean
  operations: boolean
  jobs: boolean
  reports: boolean
  spaces: boolean
  boards: boolean
  dialog: boolean
  metricsCenter: boolean
  dataCenter: boolean
  manageData: boolean
  manageAccess: boolean
  canQuery: boolean
  metrics: { code: Metric; version: number; name: string; formula: string; aliases: string[] }[]
  dimensions: Dimension[]
  regions: string[]
  channels: string[]
  snapshot: Snapshot | null
}
export type Amount = Partial<Record<Metric, number>>
export interface Row {
  label: string
  previous: Amount
  current: Amount
  delta: number
}
export interface Analysis {
  plan: Plan
  snapshot: Snapshot
  rows: Row[]
  total: Row | null
}
export function value(a: Amount, metric: Metric) {
  const result = a[metric]
  if (result == null) throw new Error('指标权限已变化，请刷新周报。')
  return result
}
export function money(n: number) {
  return (n / 1_000_000).toLocaleString('zh-CN', { maximumFractionDigits: 6 })
}
export function rate(n: number, base: number) {
  if (base <= 0) return '—'
  return (n > base ? '+' : '') + (((n - base) * 100) / base).toFixed(2) + '%'
}
export function change(delta: number) {
  if (!delta) return '持平'
  return (delta > 0 ? '增加 ' : '减少 ') + money(Math.abs(delta)) + ' 万元'
}

export const bridge = 'staffos-platform-portal-v1'
export function notifyPortal(type: string, payload: object) {
  if (window.parent !== window) window.parent.postMessage({ channel: bridge, type, payload }, location.origin)
}

const messages: Record<number, string> = {
  400: '无法确定查询条件。请指定一个可用指标，按上一个完整自然周提问。',
  401: '登录已过期，请回到 StaffOS 重新登录。',
  403: '当前账号无权访问此数据或操作。',
  409: '完整数据尚未就绪，或批次已变化。请重新加载周报。',
  422: '关联视图的匹配字段有重复值，请检查数据模型。',
  429: '模型额度不足或队列繁忙。可改用指标和筛选，或查看本月用量。',
  502: '模型暂时不可用，仍可手动筛选和切换指标。',
  503: '身份或数据服务暂时不可用，请稍后重试。',
}
export class ApiError extends Error {
  constructor(public status: number, public questionScope = false) {
    super(questionScope ? '问题中的区域或渠道超出当前可用范围。请修改后重试，本次没有取数。' : messages[status] ?? '查询失败，请稍后重试。')
  }
}
export function submissionId() {
  return Array.from(crypto.getRandomValues(new Uint8Array(18)), (b) => b.toString(16).padStart(2, '0')).join(
    '',
  )
}
export async function api<T>(path: string, body?: object): Promise<T> {
  const upload = body instanceof FormData
  const response = await fetch('/api/analytics/' + path, {
    method: body ? 'POST' : 'GET',
    headers: upload
      ? { 'X-Analytics-Request': '1' }
      : {
          'Content-Type': 'application/json',
          'X-Analytics-Request': '1',
          ...(path === 'questions' || path === 'dialog/ask' ? { 'Idempotency-Key': submissionId() } : {}),
        },
    body: upload ? body : JSON.stringify(body),
    cache: 'no-store',
    redirect: 'error',
    credentials: 'same-origin',
    signal: AbortSignal.timeout(50000),
  })
  if (response.status === 401) {
    window.dispatchEvent(new Event('analytics-expired'))
    notifyPortal('SESSION_EXPIRED', { reason: 'session_expired' })
  }
  if (!response.ok)
    throw new ApiError(response.status, response.status === 403 &&
      (path === 'questions' || path === 'dialog/ask') && response.headers.get('X-Analytics-Reason') === 'QUESTION_SCOPE')
  return response.json()
}
export const catalog = (workspace = false) => api<Catalog>(workspace ? 'catalog?workspace=true' : 'catalog')
export function query(info: Catalog, plan: Plan, question?: string): Promise<Analysis> {
  const { snapshot } = info
  if (!info.canQuery)
    return api('dashboards/sales/render', { region: plan.region, channel: plan.channel, snapshot })
  return api(question ? 'questions' : 'queries', { plan, question, snapshot })
}
