"""Read back a native Playwright fill consistently during demo and replay."""

# Chromium may turn each line of a contenteditable fill into a DIV. innerText
# counts both the line box and the BR placeholder in an empty DIV, and may
# collapse spaces. Decode only this plain structure, never flatten arbitrary HTML.
_READ = """e => {
    if (!e.isConnected) return null
    if (typeof e.value === 'string') return e.value
    const displayed = e.innerText
    if (!e.isContentEditable || !e.childNodes.length) return displayed
    const lines = []
    for (const row of e.childNodes) {
        // With no initial placeholder Chromium keeps line one as a text node.
        if (!lines.length && row.nodeType === Node.TEXT_NODE) {
            lines.push(row.textContent)
            continue
        }
        if (row.nodeName !== 'DIV' || !row.getClientRects().length ||
            getComputedStyle(row).visibility !== 'visible') return displayed
        if (row.childNodes.length === 1 && row.firstChild.nodeName === 'BR') {
            lines.push('')
        } else if ([...row.childNodes].every(n => n.nodeType === Node.TEXT_NODE)) {
            lines.push(row.textContent)
        } else return displayed
    }
    // Chromium inserts NBSP to preserve repeated spaces in normal white-space.
    // Preserve the number of spaces and the original script argument.
    return {rich: lines.join('\\n')}
}"""


async def observed_text_matches(target, expected):
    value = await target.evaluate(_READ)
    expected = expected.replace("\r\n", "\n").strip()
    if isinstance(value, dict):
        return value["rich"].strip().replace("\xa0", " ") == expected.replace("\xa0", " ")
    return value is not None and value.replace("\r\n", "\n").strip() == expected
