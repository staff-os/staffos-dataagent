import type { Asset } from './data'
export const charts = {
  BAR: '柱形图',
  LINE: '折线图',
  PIE: '环形图',
  PIVOT: '透视表',
  TABLE: '明细表',
  NUMBER: '指标卡',
}
export interface Box {
  x: number
  y: number
  width: number
  height: number
  note: string
  accent: 'JADE' | 'SLATE' | 'AMBER' | 'BLUE'
  locked: boolean
}
export const accents = { JADE: '#15816b', BLUE: '#4175bf', AMBER: '#b97718', SLATE: '#58687c' }
export function place(b?: Box | null) {
  if (!b) return
  return {
    gridColumn: b.x + 1 + ' / span ' + b.width,
    gridRow: b.y + 1 + ' / span ' + b.height,
    '--accent': accents[b.accent],
  }
}
export function fits(b: Box, others: Box[]) {
  return (
    b.width >= 6 &&
    b.width <= 24 &&
    b.height >= 10 &&
    b.height <= 48 &&
    b.x >= 0 &&
    b.x + b.width <= 24 &&
    b.y >= 0 &&
    b.y + b.height <= 256 &&
    !others.some((o) => b.x < o.x + o.width && o.x < b.x + b.width && b.y < o.y + o.height && o.y < b.y + b.height)
  )
}
export function vacancy(boxes: Box[], wide = false) {
  const box: Box = { x: 0, y: 0, width: wide ? 24 : 12, height: 25, accent: 'JADE', note: '', locked: false }
  for (let y = 0; y <= 231; y++)
    for (let x = 0; x <= 24 - box.width; x++) {
      const next = { ...box, x, y }
      if (fits(next, boxes)) return next
    }
  return null
}
export function arrange(tiles: Tile[]) {
  const boxes: Box[] = []
  for (const t of tiles) boxes.push(vacancy(boxes, t.wide)!)
  return boxes
}
export interface Tile {
  box?: Box | null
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
