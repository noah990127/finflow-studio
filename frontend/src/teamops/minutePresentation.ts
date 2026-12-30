import type { Minutes, Segment } from './meetingApi'

const order: (keyof Minutes)[] = ['decisions', 'risks', 'questions', 'facts', 'topics', 'opinions']
export type MinuteSources = Partial<Record<keyof Minutes, string[]>>

// Source IDs are assigned by Studio. A stale, missing or foreign reference must never
// locate another transcript, nor be guessed from the position of a paragraph.
export function minuteSections(minutes: Minutes | undefined, sources: MinuteSources | undefined, segments: Segment[]) {
  if (!minutes) return []
  const positions = new Map(segments.map((s, index) => [s.id, { id:s.id, at:s.at, ordinal:index + 1 }]))
  return order.flatMap(key => {
    if (!minutes[key]?.length) return []
    const ids = sources?.[key]
    return [{ key, lines:minutes[key].map((text, index) => ({
      text, citation: ids?.length === minutes[key].length ? positions.get(ids[index]!) : undefined,
    })) }]
  })
}

// Style only fixed headings. The sequence of text nodes is the exact approved plaintext payload.
export function minuteMailParts(body: string) {
  return body.split(/(^(?:【(?:会议决策|共同行动项|风险与阻塞|待确认事项|关键事实与进展|会议议题|讨论意见（非决议）)】)$)/mu)
    .map((text, index) => ({ text, heading:index % 2 === 1 }))
}
