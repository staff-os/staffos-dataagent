import type { Asset } from './data'
export const charts = {
  BAR: '柱形图',
  LINE: '折线图',
  PIE: '环形图',
  PIVOT: '透视表',
  TABLE: '明细表',
  NUMBER: '指标卡',
}
export interface Tile {
  title: string
  metric: string
  chart: keyof typeof charts
  groups: string[]
  window: string
  time: string | null
  compare: string
  wide: boolean
  bounds?: { start: string | null; end: string | null; filters: Record<string, string> } | null
}
export interface Board {
  title: string
  tiles: Tile[]
}
export interface Boards {
  boards: Asset<Board>[]
  edit: boolean
  editable: string[]
}
