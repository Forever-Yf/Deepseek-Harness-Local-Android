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


const {AgentModel,modelSelectionProjectionDefinition: selectionProjection}=await import(entry("dsh-agent"))
async function compare(oldEffort,nextEffort,{isDefault=false,fallback=false,pressure=true,queuedEffort}={}){
 const old={ ...selected, reasoningEffort:oldEffort }
 const header=isDefault?{config:old,adapterDefaults:{reasoningEffort:true}}:{config:old}
 let state=selectionProjection.init()
 const session={toolHistory:()=>[],id:'test-recheck',requestHeader:()=>header,
    append(type,data){state=selectionProjection.apply(state,{type,data})}}
 session.append('request/header',{header})
 const model=new AgentModel(()=>state,session,{...old})
 const agent={model,session,options:{...old}}
 const next={...selected,reasoningEffort:nextEffort}
 model.select(next)
 assert.deepEqual(model.current(),next)
 const adapter=sol()
 const engine=Object.create(basic.BasicCompactionEngine.prototype)
 let streams=[],payloads=[],hooks={},log=[]
 globalThis.fetch=async(_,init)=>{payloads.push(JSON.parse(init.body));return new Response('{"error":{"message":"offline fixture"}}',{status:400,headers:{"content-type":"application/json"}})}
 Object.assign(engine,{answeredRoute:{ stateOf:()=>fallback?{...old,provider:"another"}:old },config:basic.resolveConfig({}),
   ctx:{logger:{warn:s=>log.push(s)},on:(name,cb)=>{hooks[name]=cb},llm:{
      resolveModelInfo:(provider,model)=>provider==='another'?Promise.reject(new Error('other model failed')):adapter.resolveModel(provider,model),
      stream(options){streams.push(options.reasoningEffort);return adapter.stream(options)}
   }},
 })
 engine._registerAutomaticCompaction()

 const events=[]
 const signal=new AbortController().signal
 const toMsg=(role,text)=>({role,content:[{type:"text",text}],source:role==="user"?{kind:"user"}:old})
 Object.assign(session,{requestContext:()=>({contextWindow:1e6}),surface:{nodes:[0,1],replaceGeneration:0},seq:0,
   eventAt:seq=>events[seq],deriveEventMessage:e=>e.data.message,append(type,data){
    const e={type,data,seq:events.length};events.push(e);session.seq=events.length;return e
   }})
 session.append('user/message',{message:toMsg("user","example question")})
 session.append('assistant/message',{message:toMsg("assistant","example answer")})
 agent.runMaintenance=work=>work(signal)
 engine.config=basic.resolveConfig({thresholdRatio:0.001,retainTail:false})
 engine.pressureFailures=new WeakMap()
 engine.ctx.get=()=>undefined
 engine.ctx.waterfall=(_,__,next)=>next()
 engine.ctx.sessions={flush:async()=>{}}
 engine.ctx.tokenMeter={measure:()=>({nodes:[0,1].map(seq=>({seq,tokens:3000,heuristicTokens:3000})),totalTokens:6000,surfaceTokens:6000})}
 if(pressure){
  session.append("turn/start",{turn:2})
  const modelSelection = model.current()
  // A preference queued after preparation only applies to the next step.
  if (queuedEffort) model.current = () => ({ ...next, reasoningEffort: queuedEffort })
  await hooks["agent/pre-step"]({agent,signal,modelSelection},()=>{})
 }else await engine.compactNow(agent,signal).catch(e=>log.push(e.message))
 if(!payloads.length) console.log('diag',log,events.map(e=>e.type))
 assert.equal(payloads.length,1)
 assert.equal(payloads[0].reasoning.effort,nextEffort==="off"?"none":nextEffort)
}
await compare('off','high',{pressure:false})
await compare('high','off',{pressure:false})
await compare('off','high')
await compare('high','off')

await compare('off','high',{isDefault:true})
await compare('off','high',{queuedEffort:'medium'})
await compare('high','off',{queuedEffort:'high'})
console.log('PASS current effort on automatic and manual summaries')
const adapter=sol()
const big='中'.repeat(350000)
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
const policy = { ...adapter.providerRetryPolicy(selected.provider), initialDelayMs: 1, maxDelayMs: 1 }
const finish = reason => ({agent, turn: 1, step: 1, signal, config: selected, retryPolicy:policy,reason})
for (const [kind,response] of [
 ['html413',()=>new Response('<html><head>Gateway</head><body>Request entity not accepted</body></html>',{status:413})],
 ['empty413',()=>new Response(null,{status:413})],
 ['zh413',()=>new Response('超过请求体限制',{status:413})],
 ['gateway413',()=>new Response("Payload Too Large",{status:413})],
 ['gateway413json',()=>new Response(JSON.stringify({error:{type:'request_too_large',message:'Request body too large'}}),{status:413,headers:{'content-type':'application/json'}})],
 ['socket',()=>{throw new TypeError("fetch failed",{cause:Object.assign(Error('socket lost'),{code:'ECONNRESET'})})}],
]) {
 let bytes, calls=0
 globalThis.fetch=async (_,init)=>{bytes=Buffer.byteLength(init.body);calls++;return response()}
 try{
   session.append('step/start');let reason;do {for await(const chunk of adapter.stream({...selected,messages:[{role:'user',content:[{type:'text',text:big}]}]})) if(chunk.type==='finish')reason=chunk.reason; }while(calls<7&&(await recover(finish(reason),async()=>undefined))?.kind==='retry');assert.equal(calls,kind==="socket"?2:1,kind);assert.equal(reason.failure.code,kind==="socket"?"TRANSPORT":"CONTEXT_WINDOW_EXCEEDED")
 }catch(err){throw err}
}

await retryFiber.dispose()
assert(retryFiber.isDisposed)
assert.equal(await recover(null, () => "detached"), "detached")
await retryContext.fiber.dispose()
console.log("PASS PI upload retry policy and 413")
