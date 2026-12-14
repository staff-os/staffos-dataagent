export interface Asset<T> { id: string; revision: number; owner: number; body: T }
export interface Field { key: string; name: string; role: string; type: string }
export interface Source { name: string; binding: string }
export interface Definition { name: string; source: string; view: string; fields: Field[] }
export interface Dataset { draft?: Definition; published?: Definition; version: number }
export interface Policy {
  subject: 'USER' | 'ORG'; member: number; enabled: boolean
  regions: string[]; channels: string[]; metrics: string[]; dimensions: string[]; datasets: string[]
}
export interface Directory {
  canProfile: boolean; canManage: boolean; canAuthorize: boolean; canPreview: boolean
  bindings: { key: string; engine: string; schema: string; views: string[] }[]
  sources: Asset<Source>[]
  datasets: Asset<Dataset>[]
  policies: Asset<Policy>[]
  limits: Pick<Policy, 'channels'|'regions'|'dimensions'|'metrics'>
}
export interface Preview { fields: Field[]; rows: Record<string, string | null>[] }
export const roles: Record<string, string> = { DIMENSION: '维度', MEASURE: '度量', TIME: '时间', ID: '标识' }
