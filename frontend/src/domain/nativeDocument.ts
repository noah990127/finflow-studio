import { marked, type Token } from 'marked'
import DOMPurify from 'dompurify'

export function isNativeDocument(name: string, format = '') {
  return /\.(md|markdown)$/i.test(name) || ['markdown', 'md', 'text/markdown'].includes(format.toLowerCase())
}

// Renderers are independent of storage and versioning; additional text formats can register here.
const renderers: Record<string, (source: string) => string> = {
  markdown: source => marked.parse(source, { async: false, gfm: true }) as string,
}
export function renderNativeDocument(source: string, format = 'markdown', allowImages = false) {
  const render = renderers[format]
  if (!render) throw new Error('不支持的文档格式')
  return sanitizeDocumentHtml(render(source), allowImages)
}

function sanitizeDocumentHtml(html: string, allowImages: boolean) {
  return DOMPurify.sanitize(html, {
    ALLOWED_TAGS: ['p', 'br', 'hr', 'h1', 'h2', 'h3', 'h4', 'h5', 'h6', 'strong', 'em', 'del', 'blockquote', 'ul', 'ol', 'li', 'pre', 'code', 'a', 'table', 'thead', 'tbody', 'tr', 'th', 'td', 'details', 'summary', ...(allowImages ? ['img'] : [])],
    ALLOWED_ATTR: ['href', 'title', 'start', 'colspan', 'rowspan', ...(allowImages ? ['src', 'alt'] : [])],
  })
}

// Split only actual top-level Mermaid fences, not example text inside another code block.
export function markdownDiagramSections(source: string): Array<{ kind: 'markdown'; tokens: Token[] } | { kind: 'mermaid'; source: string }> {
  const sections: Array<{ kind: 'markdown'; tokens: Token[] } | { kind: 'mermaid'; source: string }> = []
  let tokens: Token[] = []
  const flush = () => { if (tokens.length) sections.push({ kind: 'markdown', tokens }); tokens = [] }
  for (const token of marked.lexer(source, { gfm: true })) {
    if (token.type === 'code' && 'lang' in token && token.lang?.trim().toLowerCase() === 'mermaid' && 'text' in token) {
      flush(); sections.push({ kind: 'mermaid', source: String(token.text) })
    } else tokens.push(token)
  }
  flush()
  return sections
}

export function renderNativeSections(source: string, format = 'markdown', allowImages = false) {
  const sections = format === 'markdown' ? markdownDiagramSections(source) : []
  if (!sections.some(section => section.kind === 'mermaid'))
    return [{ kind: 'html' as const, content: renderNativeDocument(source, format, allowImages) }]
  return sections.map(section => section.kind === 'mermaid'
    ? { kind: 'mermaid' as const, content: section.source }
    : { kind: 'html' as const, content: sanitizeDocumentHtml(marked.parser(section.tokens), allowImages) })
}

export function linkResourceReferences(html: string, resources: Array<{ id: string; name: string }>) {
  const names = new Map(resources.map(r => [r.id, r.name]))
  const root = document.createElement('div')
  root.innerHTML = html
  const walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT)
  const nodes: Text[] = []
  while (walker.nextNode()) nodes.push(walker.currentNode as Text)
  for (const node of nodes) {
    if (node.parentElement?.closest('a,pre')) continue
    const matches = [...node.data.matchAll(/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/gi)].filter(m => names.has(m[0]))
    if (!matches.length) continue
    const fragment = document.createDocumentFragment()
    let start = 0
    for (const match of matches) {
      fragment.append(node.data.slice(start, match.index))
      const link = document.createElement('a'); link.href = './' + match[0]; link.textContent = names.get(match[0])!
      fragment.append(link); start = match.index! + match[0].length
    }
    fragment.append(node.data.slice(start)); node.replaceWith(fragment)
  }
  return root.innerHTML
}
