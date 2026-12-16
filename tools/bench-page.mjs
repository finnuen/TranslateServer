// Times a 15-segment Lemon MTL-style page against a running server.
// Usage: node ts-bench-page.mjs [baseUrl] [modelId] [kind=plamo|hy]
const base = (process.argv[2] || 'http://127.0.0.1:18080').replace(/\/+$/, '')
const model = process.argv[3] || 'plamo-0.8b'
const kind = process.argv[4] || 'plamo'
const ja = [
  'おはよう、元気？',
  'もう遅いよ。',
  '待って！',
  'どこに行くの？',
  'ちょっと待ってて。',
  'これは何？',
  '知らないよ。',
  '本当に？',
  'うん、そうだよ。',
  'ありがとう。',
  'どういたしまして。',
  'また明日ね。',
  '気をつけて。',
  'おやすみ。',
  'またね！',
]
const source = kind === 'hy' ? 'Japanese' : 'Japanese'
const target = kind === 'hy' ? 'English' : 'English'
const prompt = [
  'You are a professional manga translator.',
  '',
  'Translation requirements:',
  `- Translate every input segment from ${source} into natural ${target}.`,
  '- Preserve meaning, character voice, emotional tone, relationship nuance, emphasis, and sound effects.',
  '',
  'Output requirements:',
  '- Each input segment has a numeric id.',
  '- Return only a JSON array of strings, one translated string per segment, in the same order.',
  '',
  'Segments:',
  ...ja.map((t, i) => `${i}: ${t}`),
  '',
].join('\n')
const body = JSON.stringify({
  model,
  stream: true,
  messages: [
    { role: 'system', content: 'You translate manga dialogue. Reply with a JSON array of strings only.' },
    { role: 'user', content: prompt },
  ],
})
const started = performance.now()
const response = await fetch(`${base}/v1/chat/completions`, {
  method: 'POST',
  headers: { 'Content-Type': 'application/json' },
  body,
})
if (!response.ok) {
  console.error('HTTP', response.status, await response.text())
  process.exit(1)
}
const reader = response.body.getReader()
const decoder = new TextDecoder()
let buffer = ''
let content = ''
let first = null
let chunks = 0
while (true) {
  const { value, done } = await reader.read()
  if (done) break
  buffer += decoder.decode(value, { stream: true })
  let idx
  while ((idx = buffer.indexOf('\n')) >= 0) {
    const line = buffer.slice(0, idx).trimEnd()
    buffer = buffer.slice(idx + 1)
    if (!line.startsWith('data:')) continue
    const data = line.slice(5).trim()
    if (data === '[DONE]') continue
    const root = JSON.parse(data)
    if (root.error) { console.error('ERROR', root.error); process.exit(1) }
    const choice = root.choices?.[0]
    const piece = choice?.delta?.content
    if (typeof piece === 'string' && piece.length) {
      if (first === null) first = performance.now() - started
      content += piece
      chunks++
    }
  }
}
const total = performance.now() - started
let parsed = null
try { parsed = JSON.parse(content) } catch {}
console.log(JSON.stringify({
  model,
  kind,
  segments: 15,
  totalMs: Math.round(total),
  firstTokenMs: first === null ? null : Math.round(first),
  chunks,
  validJsonArray: Array.isArray(parsed) && parsed.length === 15,
  sample: Array.isArray(parsed) ? parsed.slice(0, 3) : content.slice(0, 120),
}))
