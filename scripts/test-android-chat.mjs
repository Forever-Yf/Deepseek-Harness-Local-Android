// Exercise packaged JS only. No API credentials, device, server, or network.
import assert from "node:assert/strict"
import { createRequire, registerHooks } from "node:module"
import path from "node:path"
import { pathToFileURL } from "node:url"

assert(process.argv[2], "usage: node scripts/test-android-chat.mjs RUNTIME_ROOT")
const modules = path.resolve(process.argv[2], "lib/node_modules")
const load = createRequire(path.join(modules, "chat-probe.cjs"))
const entry = name => pathToFileURL(load.resolve("@deepseek-ai/" + name)).href
const extras = new Map([
  [entry("dsh-compaction-basic"), "resolveConfig, inputLimit"],
  [entry("dsh-llm-pi-ai"), "resolveProfiles"],
])
// Expose real module-private functions to this process only.
registerHooks({ load(url, context, next) {
  const result = next(url, context)
  return extras.has(url)
    ? { ...result, source: String(result.source) + "\nexport { " + extras.get(url) + " };\n" }
    : result
} })
globalThis.fetch = () => assert.fail("unexpected fetch")
const basic = await import(entry("dsh-compaction-basic"))
const pi = await import(entry("dsh-llm-pi-ai"))
const ds = await import(entry("dsh-llm-deepseek"))
const retry = await import(entry("dsh-llm-retry"))

const selected = { provider: "mock", model: "openai.gpt-6.1-sol", reasoningEffort: "high" }
function sol(reasoning) {
  const profiles = pi.resolveProfiles({ mock: {
    api: "openai-responses", baseURL: "https://fixture.invalid/v1", reasoning,
    models: [{
      id: selected.model, input: ["text"],
      reasoningEfforts: { off: null, low: "low", medium: "medium", high: "high" },
    }],
  } })
  return new pi.PiAiAdapter({ profiles: () => profiles, resolveApiKey: () => "offline" })
}
const info = await sol().resolveModel(selected.provider, selected.model)
const stop = Error("request captured")
async function summary({ config = {}, header = { config: selected }, answered = null, metadata = info, adapter } = {}) {
  // AgentModel.current() removes effort when it came from an adapter default.
  const choice = header?.adapterDefaults?.reasoningEffort
    ? { provider: selected.provider, model: selected.model } : header?.config ?? selected
  const agent = {
    session: { toolHistory: () => [], id: "local", requestHeader: () => header },
    options: selected, model: { current: () => answered ? { provider: answered.provider, model: answered.model } : choice },
  }
  let actual
  const engine = Object.create(basic.BasicCompactionEngine.prototype)
  Object.assign(engine, {
    answeredRoute: { stateOf: () => answered }, config: basic.resolveConfig(config),
    ctx: { llm: {
      resolveModelInfo: (...args) => adapter ? adapter.resolveModel(...args) : metadata,
      stream(options) { actual = options; if (adapter) return adapter.stream(options); throw stop },
    } },
  })
  await assert.rejects(engine.summarize({ messages: [], inputTokens: 1 }, agent), e => adapter ? e.message.includes("offline fixture") : e === stop)
  assert.equal(actual.purpose, "compaction")
  return actual
}

for (const reasoning of [undefined, "medium"]) {
  let payload
  globalThis.fetch = async (_, init) => {
    payload = JSON.parse(init.body)
    return new Response('{"error":{"message":"offline fixture"}}', {
      status: 400, headers: { "content-type": "application/json" },
    })
  }
  const request = await summary({ adapter: sol(reasoning) })
  assert.equal(request.reasoningEffort, "high")
  assert.equal(payload.model, selected.model)
  assert.equal(payload.reasoning.effort, "high")
}
assert.equal((await summary({ header: null })).reasoningEffort, "high")
assert.equal((await summary({ header: { config: { ...selected, reasoningEffort: "off" } } })).reasoningEffort, "off")
for (const options of [
  { header: { config: selected, adapterDefaults: { reasoningEffort: true } } },
  { header: { config: { ...selected, reasoningEffort: "unsupported" } } },
  { metadata: {} },
  { answered: { ...selected, provider: "different" } },
  { answered: { ...selected, model: "different" } },
  { config: { summarizationProvider: "mock", summarizationModel: selected.model } },
]) {
  assert.equal("reasoningEffort" in await summary(options), false)
}
console.log("#60 verified Sol Responses payload, explicit off, defaults, unsupported and alternate routes")

const config = ds.resolveAdapterOptions({ baseURL: "https://fixture.invalid/anthropic" })
const source = Object.assign(Error("socket lost"), { code: "ECONNRESET" })
const reset = () => { throw new TypeError("fetch failed", { cause: source }) }
const headers = { "x-ds-request-id": "request-1", "x-ds-trace-id": "trace-2" }
async function run(text, respond = reset, connection = config) {
  let bytes, failure
  const adapter = new ds.DeepSeekAdapter({
    options: () => connection, prepareExtensions: () => ({ fields: {}, accept() {} }),
    resolveAuth: () => ({ headers: {} }), resolveFiles: () => ({}), resolveUserId: () => "local",
  })
  globalThis.fetch = async (_, req) => {
    bytes = Buffer.byteLength(req.body)
    assert(req.body.includes(text), "request must reach fetch intact")
    return respond()
  }
  await assert.rejects(adapter.stream({
    provider: "deepseek", model: config.models[0].id,
    messages: [{ role: "user", content: [{ type: "text", text }] }],
  }).next(), error => { failure = error; return true })
  assert(bytes > Buffer.byteLength(text))
  return { error: failure, bytes }
}
const big = "中".repeat(350000)
const large = await run(big)
assert.equal(large.error.code, "TRANSPORT")
assert.equal(large.error.cause.cause, source)
assert(large.error.message.includes("(" + large.bytes + " B)"))
assert.match(large.error.message, /ECONNRESET.*request body 1.0 MB/)
const huge = await run("a".repeat(40 * 1024 * 1024))
assert.match(huge.error.message, /\/compact.*40.0 MB/)
const small = await run("hello")
const custom = await run(big, reset, ds.resolveAdapterOptions({ retryPolicy: { mode: "normal", maxRetries: 5 } }))
const offline = await run(big, () => { throw Object.assign(Error("offline"), { code: "ENETUNREACH" }) })
const postHeaders = await run(big, () => new Response(new ReadableStream({
  start(controller) { controller.error(source) },
}), { headers }))
for (const { error } of [small, custom, offline, postHeaders]) {
  assert.equal(error.code, "TRANSPORT")
  assert.doesNotMatch(error.message, /upload interrupted/)
}
assert.equal(postHeaders.error.failure.requestId, "request-1")
assert.equal(postHeaders.error.failure.traceId, "trace-2")
const rejected = await run(big, () => new Response("gateway", { headers, status: 413 }))
assert.equal(rejected.error.code, "CONTEXT_WINDOW_EXCEEDED")
assert.equal(rejected.error.failure.status, 413)
assert.equal(rejected.error.failure.requestId, "request-1")
assert.equal(rejected.error.failure.traceId, "trace-2")
assert.equal(basic.inputLimit(rejected.error, { input: { inputTokens: 9200 } }), 4600)
assert.equal((await run(big, () => new Response("quota", { status: 429 }))).error.code, "RATE_LIMIT")
console.log("#108 verified UTF-8 and 40 MiB payloads, 413 recovery, 429, offline and post-header resets")

// Execute the shipped retry listener and projection, replacing only timers' delays.
let recover, projection, state
const retryContext = new (await import(entry("cordis"))).Context()
// Cordis restarts the root on dispose; a plugin's own fiber is disposable.
const retryFiber = await retryContext.use(function retryFixture() {})
assert(retryFiber.isLive)
await retry.apply({
  fiber: retryFiber,
  sessionProjections: { register(p) {
    projection = p
    state = p.init()
    return { stateOf: () => state }
  } },
  on(name, handler) { assert.equal(name, "agent/request-finish"); recover = handler; return () => {} },
})
const session = {
  append(type, data) { state = projection.apply(state, { type, data }) },
  surface: { replaceGeneration: 0 }, requestHeader: () => ({ config: selected }),
}
const agent = { session }
const signal = new AbortController().signal
const policy = { ...config.retryPolicy, initialDelayMs: 1, maxDelayMs: 1 }
const finish = ({ error }, retryPolicy = policy) => ({
  agent, turn: 1, step: 1, signal, config: selected, retryPolicy,
  reason: { kind: "error", failure: error.failure },
})
const next = () => undefined
const attempt = async (...args) => (await recover(finish(...args), next))?.kind
assert.equal(await attempt(large), "retry")
assert.equal(await attempt(large), undefined)
assert.equal(await attempt(huge), "retry")
assert.equal(await attempt(huge), undefined)
session.append("step/start")
assert.equal(await attempt(huge), "retry")
for (const sample of [small, postHeaders, offline, custom]) {
  session.append("step/start")
  for (let n = 0; n < policy.maxRetries; n++) assert.equal(await attempt(sample), "retry")
  assert.equal(await attempt(sample), undefined)
}
session.append("step/start")
assert.equal(await attempt(large, { ...policy, maxRetries: 0 }), undefined)
for (let n = 0; n < 3; n++) assert.equal(await attempt(large, { ...policy, mode: "always" }), "retry")
await retryFiber.dispose()
assert(retryFiber.isDisposed)
assert.equal(await recover(null, () => "detached"), "detached")
await retryContext.fiber.dispose()

// Verify that a 413 only schedules a resend after compaction has advanced
// the durable session surface, and respects the existing one-retry budget.
let overflow, calls = 0, progress = false
const engine = Object.create(basic.BasicCompactionEngine.prototype)
Object.assign(engine, {
  ctx: { on(name, handler) { if (name === "agent/request-finish") overflow = handler } },
  overflowAgents: new WeakMap(), overflowRetries: new WeakMap(), config: basic.resolveConfig(),
  async compactIfNeeded(_, trigger) {
    assert.equal(trigger, "context-overflow")
    calls++
    if (progress) session.surface.replaceGeneration++
    return null
  },
})
engine._registerAutomaticCompaction()
assert.equal(await overflow(finish(large), next), undefined)
assert.equal(await overflow({ ...finish(rejected), signal: AbortSignal.abort() }, next), undefined)
assert.equal(calls, 0)
assert.equal(await overflow(finish(rejected), next), undefined)
progress = true
assert.deepEqual(await overflow(finish(rejected), next), { kind: "retry" })
assert.equal(await overflow(finish(rejected), next), undefined)
assert.equal(calls, 2)
console.log("#108 retry projection and compaction progress, cancellation and retry budgets passed")

// Exercise the actual answered-history selection, balanced tool-call cuts,
// and deferred compaction on output exhaustion (assistant/attempt first).
const events = [
  { seq: 0, type: "user/message" },
  { seq: 1, type: "assistant/message", data: { message: { content: [{ type: "text", text: "ok" }] } } },
  { seq: 2, type: "user/message" },
]
session.eventAt = seq => events[seq]
session.deriveEventMessage = event => event.data.message
engine.ctx.tokenMeter = { measure: () => ({ nodes: session.surface.nodes.map(seq => ({ seq, tokens: 8 })) }) }
engine.ctx.logger = { warn() {} }
const cut = { ...finish(large), reason: { kind: "max-tokens", maxTokens: 16 } }
session.surface.nodes = [0]
engine.overflowRetries.delete(agent)
assert.equal(await overflow(cut, next), undefined)
session.surface.nodes = [0, 1, 2]
async function defer(compact, live = signal) {
  engine.overflowRetries.delete(agent)
  let started = false
  engine.compactIfNeeded = async () => { started = true; return compact() }
  const action = await overflow({ ...cut, signal: live }, next)
  assert.equal(action.kind, "retry")
  assert.equal(started, false)
  await action.beforeResend()
  assert(started)
}
await assert.rejects(defer(() => null), { code: "COMPACTION_FAILED", message: /unchanged/ })
await assert.rejects(defer(() => { throw rejected.error }), error => {
  assert.equal(error.code, "COMPACTION_FAILED")
  assert.equal(error.cause, rejected.error)
  assert.match(error.message, /CONTEXT_WINDOW_EXCEEDED/)
  return true
})
await defer(() => { session.surface.replaceGeneration++; return null })
await defer(() => { session.surface.replaceGeneration++; throw Error("secondary failure after commit") })
const abort = new AbortController()
await assert.rejects(defer(() => { abort.abort(); return null }, abort.signal), { name: "AbortError" })
console.log("#60 verified deferred recovery, no-progress stop, failure cause, post-commit recovery and cancellation")
