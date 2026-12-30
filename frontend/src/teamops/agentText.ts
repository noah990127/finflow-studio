import { Marked } from 'marked'

function escape(value: string) {
  return value.replaceAll('&','&amp;').replaceAll('<','&lt;').replaceAll('>','&gt;')
}

// Never create links, remote embeds or actionable controls from a model's answer.
// Only verified tool evidence supplies the buttons below the answer.
const parser = new Marked({ async:false, gfm:true, breaks:true, renderer:{
  html({text}) { return escape(text) },
  image({text}) { return escape(text) },
  link({tokens}) { return this.parser.parseInline(tokens) },
  checkbox({checked}) { return checked ? '☑ ' : '☐ ' },
} })
export function agentMarkdown(value: string) {
  try {
    return parser.parse(value, { async:false })
  } catch {
    return '<p>'+escape(value).replaceAll('\n','<br>')+'</p>'
  }
}
