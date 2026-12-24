// Exercise the APK fast-mode plugin against the packaged loop and model projection.
import assert from "node:assert/strict"
import { copyFile, mkdir, mkdtemp, rm, symlink, writeFile } from "node:fs/promises"
import { registerHooks } from "node:module"
import os from "node:os"
import path from "node:path"
import { pathToFileURL } from "node:url"

assert(process.argv[2], "usage: node scripts/test-android-effort.mjs RUNTIME_ROOT")
const lib = path.resolve(process.argv[2], "lib")
const entry = name => pathToFileURL(path.join(lib, "node_modules/@deepseek-ai", name, "lib/index.js")).href
const loop = entry("dsh-agent-loop")
registerHooks({ load(url, ctx, next) {
  const result = next(url, ctx)
  return url === loop ? { ...result, source: String(result.source) + "\nexport { ReactLoopAgent };\n" } : result
} })
globalThis.fetch = () => assert.fail("unexpected network request")
const { AgentModel, modelSelectionProjectionDefinition: projection } = await import(entry("dsh-agent"))
const { ReactLoopAgent } = await import(loop)
const home = await mkdtemp(path.join(os.tmpdir(), "dsh-effort-"))
process.env.DSH_HOME = home
try {
  const marker = path.join(home, "fast-mode")
  const plugin = path.join(home, "android-plugins/fast-mode.mjs")
  await mkdir(path.dirname(plugin))
  await symlink(lib, path.join(home, "lib"), "dir")
  await copyFile(new URL("../app/src/main/assets/android-plugins/fast-mode.mjs", import.meta.url), plugin)
  const { apply } = await import(pathToFileURL(plugin))

  async function check(effort, fast, supportsOff, lateOverride = false) {
    if (fast) await writeFile(marker, "on")
    else await rm(marker, { force: true })
    const hooks = new Map()
    const ctx = {
      on(name, fn) { hooks.set(name, fn) },
      tools: { register() {}, getAll: () => [] },
      systemPrompt: { assemble: () => ({ contexts: [] }) },
      llm: {
        resolveModelInfo: () => ({ reasoning: { efforts: supportsOff ? [{ id: "off" }] : [{ id: "high" }] } }),
        prepareCall: config => ({ config }),
      },
    }
    await apply(ctx)
    assert(hooks.has("agent/pre-step") && !hooks.has("agent/request"))
    // Negative control. The engine must still reject late request mutations.
    if (lateOverride) hooks.set("agent/request", async (_, next) => ({ ...await next(), reasoningEffort: "off" }))
    let state = projection.init(), header
    const options = { provider: "mock", model: "M4", reasoningEffort: effort }
    const session = {
      append(type, data) { state = projection.apply(state, { type, data }) },
      requestHeader: () => header,
    }
    const agent = Object.create(ReactLoopAgent.prototype)
    const abort = new AbortController()
    Object.assign(agent, {
      id: "M4", options, session, phase: { kind: "running", abort }, loopCtx: ctx,
      model: new AgentModel(() => state, session, options),
      inbox: { claim: () => [] }, runtimeContext: { project() {} },
      dispatch: { waterfall(name, payload, next) {
        return hooks.has(name) ? hooks.get(name)({ ...payload, agent }, next) : next()
      } },
    })
    for (let step = 1; step <= 3; step++) {
      const { selection } = await agent.preStep("next-step", { turn: 1, step })
      const { config } = await agent.prepareRequest(1, step, selection, abort.signal)
      assert.equal(config.reasoningEffort, step > 1 && fast && supportsOff ? "off" : effort)
      header = config.reasoningEffort === undefined
        ? { config: { ...config, reasoningEffort: "high" }, adapterDefaults: { reasoningEffort: true } }
        : { config }
      session.append("request/header", { header })
      agent.requestHeaderLogged = true
    }
  }
  for (const effort of [undefined, "high"]) {
    await check(effort, true, true)
    await check(effort, false, true)
    await check(effort, true, false)
    await assert.rejects(check(effort, true, true, true), error =>
      error.message.includes('agent/request proposed reasoning effort "off" after step preparation fixed "' +
        (effort ?? "adapter default") + '"'))
  }
  console.log("#145 verified fast mode across 18 steps and both late-mutation guards")
} finally {
  await rm(home, { recursive: true, force: true })
}
