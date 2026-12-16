// Smoke-tests a running TranslateServer the way Lemon MTL calls it: one
// streaming chat completion with a numbered "Segments:" block, expecting a
// JSON array of translations back. Also checks /health, /v1/models and a
// non-streaming request.
//
//   node tools/smoke_test.mjs [baseUrl] [--kind plamo|hy]
//
// For a phone connected by USB:
//   adb forward tcp:18080 tcp:8080
//   node tools/smoke_test.mjs http://127.0.0.1:18080 --kind plamo

const args = process.argv.slice(2)
const base = (args.find((a) => a.startsWith('http')) || 'http://127.0.0.1:8080').replace(/\/+$/, '')
const kindIndex = args.indexOf('--kind')
const kind = kindIndex >= 0 ? args[kindIndex + 1] || 'plamo' : 'plamo'

// Filled from /health. Requests naming a different model (for example a
// stale Lemon MTL selection) fall back to the loaded model instead of failing.
let loadedModel = ''
const source = 'Japanese'
const target = kind === 'hy' ? 'English' : 'Japanese'
const segments = kind === 'hy'
  ? ['おはよう、元気？', 'もう遅いよ。', '待って！']
  : ['Good morning! Did you sleep well?', 'I told you not to wait for me.', "Let's go home together."]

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
  ...segments.map((text, index) => `${index}: ${text}`),
  '',
].join('\n')

const messages = [
  { role: 'system', content: 'You translate manga dialogue. Reply with a JSON array of strings only.' },
  { role: 'user', content: prompt },
]

async function check(name, url, init) {
  const response = await fetch(url, init)
  if (!response.ok) throw new Error(`${name}: HTTP ${response.status} ${await response.text()}`)
  return response
}

let failures = 0
function pass(message) { console.log(`  ok   ${message}`) }
function fail(message) { failures++; console.log(`  FAIL ${message}`) }

async function streamRequest(stream) {
  const started = performance.now()
  const response = await check('chat', `${base}/v1/chat/completions`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ model: loadedModel, stream, messages }),
  })
  if (!stream) {
    const root = await response.json()
    return { content: root.choices[0].message.content, ms: performance.now() - started, firstMs: null, deltas: 0 }
  }
  const reader = response.body.getReader()
  const decoder = new TextDecoder('utf-8', { fatal: false })
  let buffer = ''
  let content = ''
  let deltas = 0
  let firstMs = null
  let done = false
  while (!done) {
    const { value, done: eof } = await reader.read()
    if (eof) break
    buffer += decoder.decode(value, { stream: true })
    let newline
    while ((newline = buffer.indexOf('\n')) >= 0) {
      const line = buffer.slice(0, newline).trimEnd()
      buffer = buffer.slice(newline + 1)
      if (!line.startsWith('data:')) continue
      const data = line.slice(5).trim()
      if (data === '[DONE]') { done = true; break }
      const root = JSON.parse(data)
      if (root.error) throw new Error(`stream error: ${root.error.message}`)
      const choice = root.choices[0]
      if (choice.finish_reason == null && choice.delta && typeof choice.delta.content === 'string') {
        if (firstMs == null) firstMs = performance.now() - started
        content += choice.delta.content
        deltas++
      }
    }
  }
  return { content, ms: performance.now() - started, firstMs, deltas }
}

function verifyJsonArray(content, label) {
  if (content.includes('\uFFFD')) fail(`${label}: output contains U+FFFD (broken UTF-8)`)
  let parsed
  try {
    parsed = JSON.parse(content)
  } catch (error) {
    fail(`${label}: not valid JSON (${error.message}): ${content}`)
    return
  }
  if (!Array.isArray(parsed) || parsed.length !== segments.length) {
    fail(`${label}: expected an array of ${segments.length}, got ${content}`)
    return
  }
  if (parsed.some((item) => typeof item !== 'string' || item.trim() === '')) {
    fail(`${label}: an entry is empty or not a string: ${content}`)
    return
  }
  pass(`${label}: ${JSON.stringify(parsed)}`)
}

console.log(`base: ${base}  kind: ${kind}`)
try {
  const health = await (await check('health', `${base}/health`, {})).json()
  pass(`health: ${JSON.stringify(health)}`)
  loadedModel = typeof health.model === 'string' ? health.model : ''
  const models = await (await check('models', `${base}/v1/models`, {})).json()
  const id = models.data?.[0]?.id
  if (!id || id !== health.model) fail(`models: id ${id} does not match health model ${health.model}`)
  else pass(`models: ${id}`)
} catch (error) {
  fail(error.message)
}

for (const stream of [true, false]) {
  try {
    const result = await streamRequest(stream)
    const label = stream ? 'stream' : 'non-stream'
    if (stream) {
      if (result.deltas < 2) fail(`${label}: expected live deltas, got ${result.deltas}`)
      else pass(`${label}: ${result.deltas} deltas, first at ${Math.round(result.firstMs)} ms, done at ${Math.round(result.ms)} ms`)
    } else {
      pass(`${label}: done at ${Math.round(result.ms)} ms`)
    }
    verifyJsonArray(result.content, label)
  } catch (error) {
    fail(error.message)
  }
}

// A stale model name (Lemon MTL still holding the previous model after a
// switch in Translate Server) must fall back to the loaded model.
if (loadedModel) {
  try {
    const response = await fetch(`${base}/v1/chat/completions`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ model: 'definitely-not-loaded', stream: false, messages }),
    })
    const text = await response.text()
    if (response.status === 200) {
      const root = JSON.parse(text)
      if (root.model === loadedModel) pass(`fallback: wrong model name used ${root.model}`)
      else fail(`fallback: response model ${root.model} does not match loaded ${loadedModel}`)
      verifyJsonArray(root.choices[0].message.content, 'fallback')
    } else {
      fail(`fallback: expected 200 using the loaded model, got ${response.status} ${text.slice(0, 160)}`)
    }
  } catch (error) {
    fail(`fallback: ${error.message}`)
  }
} else {
  fail('fallback: /health did not report a model name, so chat requests cannot be checked')
}

if (failures > 0) {
  console.log(`\n${failures} check(s) failed`)
  process.exit(1)
}
console.log('\nall checks passed')
