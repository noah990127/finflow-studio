export type Matrix = { rows: string[]; columns: string[]; values: Array<Array<number | null>> }
export function validateMatrix(m: Matrix): void {
  if (!m || !Array.isArray(m.rows) || !Array.isArray(m.columns) || !Array.isArray(m.values)
    || m.rows.length > 500 || m.columns.length > 100 || m.rows.length * m.columns.length > 10000
    || !m.rows.every(x => typeof x === 'string') || !m.columns.every(x => typeof x === 'string')
    || new Set(m.rows).size !== m.rows.length || new Set(m.columns).size !== m.columns.length
    || m.values.length !== m.rows.length || m.values.some(r => !Array.isArray(r) || r.length !== m.columns.length || r.some(x => x !== null && !Number.isFinite(x)))) throw new Error('热力图维度或数值无效，缺失值请使用 null')
}
export function cellColor(value: number | null, min: number, max: number): string {
  if (value === null) return '#f2f4f7'
  const ratio = max === min ? 0.5 : (value - min) / (max - min)
  return ['#edf4fc', '#d7e7fb', '#afcfee', '#7daee0', '#417dbd'][Math.min(4, Math.max(0, Math.floor(ratio * 5)))]!
}
