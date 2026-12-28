import type { WorkspaceResource } from '../api/client'

const formats = { docx: 'Word', xlsx: 'Excel', pptx: 'PPT', pdf: 'PDF' } as const
export function formatLabel(value?: string | null) {
  const code = typeof value === 'string' && value.toLowerCase()
  if (code && Object.hasOwn(formats, code)) return formats[code as keyof typeof formats]
}

// A generated title is independent of the file type. A dot in a date or
// version number must not cause an Excel file to open as an unknown format.
export function deliverableFile(name: string, type: string) {
  if (typeof type !== 'string' || typeof name !== 'string') return
  const format = type.toLowerCase()
  const label = formatLabel(format)
  if (!label || !name.trim() || /[/\\\p{Cc}\u202a-\u202e\u2066-\u2069]/u.test(name)) return
  const suffix = name.match(/\.(docx|xlsx|pptx|pdf)$/i)?.[1]
  if (suffix && suffix.toLowerCase() !== format) return
  return { format, label, name: suffix ? name : name + '.' + format }
}

export function workspaceFile(resource?: Pick<WorkspaceResource, 'resourceType' | 'name' | 'mediaType'>) {
  if (resource?.resourceType === 'DELIVERABLE') return deliverableFile(resource.name, resource.mediaType)
}
