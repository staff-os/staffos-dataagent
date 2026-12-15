export interface Asset<T> { id: string; revision: number; owner: number; body: T }
export interface Field { key: string; name: string; role: string; type: string; description?: string }
export interface Source { name: string; binding: string; purpose?: string; disabled?: boolean }
export interface Pair { leftKey:string; rightKey:string }
export interface Arm { parent?:number; more?:Pair[]; source:string; view:string; leftKey:string; rightKey:string; kind:'LEFT'|'INNER'; outputs:Record<string,string> }
export interface Relation { more?:Pair[]; extra?:Arm[]; source?: string; view: string; leftKey: string; rightKey: string; kind: 'LEFT' | 'INNER' }
export type CleanOp='TRIM'|'LOWER'|'UPPER'|'REPLACE'|'EMPTY_NULL'|'FILL'|'REQUIRE'|'TO_NUMBER'|'TO_DATE'|'ABS'|'ROUND'
export interface CleanStep {key:string;op:CleanOp; value?:string;replacement?:string;inputType?:string}
export interface AppendSource {source:string;view:string;mapping:Record<string,string>}
export type FilterMode='ALL'|'ANY'
export type RuleOp='EQ'|'NE'|'GT'|'GE'|'LT'|'LE'|'BETWEEN'|'IN'|'NOT_IN'|'CONTAINS'|'STARTS'|'IS_NULL'|'NOT_NULL'
export interface RuleTerm {key:string;op:RuleOp;values:string[]}
export interface RuleGroup {mode:FilterMode;terms:RuleTerm[]}
export interface RowFilter {mode:FilterMode;groups:RuleGroup[]}
export type CalculationOp = 'ADD'|'SUBTRACT'|'MULTIPLY'|'DIVIDE'|'YEAR'|'QUARTER'|'MONTH'|'CONCAT'|'CASE'
export interface Calculation {
  key:string; name:string; op:CalculationOp; left?:string; right?:string; constant?:string
  condition?:RowFilter; yes?:string; no?:string
}
export interface Preparation {calculations?:Calculation[];append:AppendSource[];steps:CleanStep[];keys:string[];orderBy?:string;filter?:RowFilter}
export interface Definition {
  preparation?:Preparation
  name: string; source: string; view: string; fields: Field[]; grain?: string
  join?: Relation
  relatedFields?: Record<string, string>
}
export interface Rollback {from:number;target:number;reason:string;isolate:boolean;applicant:number;requested:string;scheduled:boolean;impact:ModelImpact}
export interface Dataset { rollback?:Rollback;draft?: Definition; published?: Definition; version: number; submittedBy?: number; retired?: boolean }
export interface Version { ref: string; name: string; fields: Field[]; legacy: boolean }
export interface DirectSettings {
  engine: string; host: string; port: number; database: string; schema: string
  username: string; tls: boolean; views: string[]
}
export interface ConnectionCheck {
  views?: { view: string; state: ConnectionCheck['state']; fieldCount: number; millis: number }[] | null
  binding: string; sourceRevision: number; at: string
  state: 'READY' | 'CONNECTED' | 'BINDING_UNAVAILABLE' | 'DATABASE_UNAVAILABLE' | 'VIEW_UNAVAILABLE' | 'INVALID_SCHEMA'
}
interface Change<T> { revision: number; actor: number; action: string; at: string; body: T }
export interface Watch {
  sourceRevision: number; minutes: number; next?: string; synced?: string; failures: number
  changes: { column: string; before?: string; after?: string }[]
  latest: Record<string,string>
}
interface PoolEvent {
  at:string; outcome:'COMPLETE'|'ACQUIRE_FAILED'|'TIMEOUT'|'REJECTED'|'FAILED'|'CANCELLED'|'SATURATED'
  acquireMillis:number; heldMillis:number|null
}
export interface Pool {
  active:number; idle:number; waiting:number; capacity:number; admissionLimit:number
  activity:{samples:number;borrowed:number;waitP95:number;heldP95:number;failures:number;saturated:number
    timeouts:number;cancelled:number;rejected:number;recent:PoolEvent[]}
}
export interface ConnectionDetail {
  monitor: { watch: Asset<Watch>; pool?: Pool }
  changes: Change<Source>[]
  checks: Change<ConnectionCheck>[]
  file?: { engine: 'CSV' | 'EXCEL'; sheet?: string; rows: number }
  credentials:Change<{sourceRevision:number;operation:string}>[]
  direct?: DirectSettings
}
export interface ModelImpact { metrics: number; studies: number; boards: number; subscriptions: number; policies: number }
export interface ModelStart { source: string; view: string }
export interface Policy {
  subject: 'USER' | 'ORG'; member: number; enabled: boolean
  regions: string[]; channels: string[]; metrics: string[]; dimensions: string[]; datasets: string[]
  modelFields: Record<string, string[]>
}
export interface Directory {
  alerts?: Record<string,string>
  canRollback:boolean;canSchedule:boolean; canAccelerate:boolean; canProfile: boolean; canManage: boolean; canAuthorize: boolean; canPreview: boolean; canPublish: boolean; canImport: boolean; canDirectConnect: boolean
  importScope: Pick<Policy, 'regions' | 'channels'>
  bindings: { key: string; engine: string; schema: string; views: string[] }[]
  sources: Asset<Source>[]
  datasets: Asset<Dataset>[]
  modelDefinitions: Record<string, Definition>
  versions: Version[]
  retirable: Record<string, Version[]>
  checks: Record<string, ConnectionCheck>
  policies: Asset<Policy>[]
  limits: Pick<Policy, 'channels'|'regions'|'dimensions'|'metrics'>
}
export interface Preview { fields: Field[]; rows: Record<string, string | null>[] }
export interface JoinPreview {
  preview: Preview
  summary: { mainRows: number; emptyKeys: number; unmatchedRows: number; resultRows: number }
}
export const joinLabels: Record<Relation['kind'], string> = { LEFT: '左关联', INNER: '内关联' }
export const roles: Record<string, string> = { DIMENSION: '维度', MEASURE: '度量', TIME: '时间', ID: '标识' }
export const sourceTypes = [
  { label: '文本类数据源', engines: ['EXCEL', 'CSV'] },
  { label: '关系型数据库', engines: ['MYSQL', 'POSTGRESQL'] },
  { label: 'SQL on Hadoop', engines: ['HIVE'] },
  { label: 'OLAP 数据库', engines: ['CLICKHOUSE'] },
]
export const engineLabels: Record<string, string> = {
  H2: '本机演示', EXCEL: 'Excel', CSV: 'CSV', MYSQL: 'MySQL',
  POSTGRESQL: 'PostgreSQL', HIVE: 'Hive', CLICKHOUSE: 'ClickHouse',
}
export const checkLabels: Record<ConnectionCheck['state'], string> = {
  READY: '连接成功，授权视图与字段检查通过',
  CONNECTED: '数据库连接成功。填写授权视图后即可保存。',
  BINDING_UNAVAILABLE: '登记连接不可用',
  DATABASE_UNAVAILABLE: '无法连接数据库，请检查网络和只读账号',
  VIEW_UNAVAILABLE: '无法读取登记视图，请检查视图和只读权限',
  INVALID_SCHEMA: '缺少建模所需的权限字段',
}
