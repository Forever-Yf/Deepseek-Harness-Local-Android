/** Use the shipped observer and reconnect logic with deterministic time. */
const { readFileSync } = require("node:fs");
const vm = require("node:vm");
const assert = require("node:assert/strict");
const src = readFileSync(__dirname + "/../app/src/main/assets/android-plugins/resume-reconnect/client.js", "utf8");
for (const scenario of ["unchanged", "remount", "dispose", "quiet", "both-events", "reverse"]) {
  let apply, dispose, now = 100000, flow = {}, timer, selected;
  const requests = [], handlers = {};
  const doc = {
    visibilityState: "visible", querySelector() { return flow; },
    addEventListener(t,h) { handlers[t] = h; }, removeEventListener() {},
  };
  const win = {
    document: doc, addEventListener(){}, removeEventListener(){},
    __ModuleLoader__: { load(o) { apply = o.factory(()=>({})).apply; } },
  };
  vm.runInNewContext(src, {
    window: win, document: doc, Date: { now: () => now }, console: { log(){} },
    setTimeout(fn, ms) { assert.equal(ms,1200); assert(!timer); timer=fn; return 1; },
    clearTimeout() { timer=null; }, clearInterval(){},
    MutationObserver: class {
      constructor(cb) { this.cb=cb; }
      observe(el) { this.el=el; el.notify=this.cb; }
      disconnect() { delete this.el.notify; }
    },
  });
  const snap = data => ({ getSnapshot:()=>data });
  const catalog = { phase: "ready", byId: {} };
  const workspace = {
    sessions: {list:snap(catalog)}, workspaces: {list:snap({phase:"ready", archivedSessionIds:["old"]})},
    openSession(id) {selected=id;}, selection: { getSnapshot:()=>({sessionId:selected}) },
  };
  apply({ connection: {state:snap("connected"), generation:snap({id:1}), reconnect(){requests.push(now);}},
    get:()=>workspace, effect(f){dispose=f();} });
  assert.equal(win.__dshOpenNativeSession("new"),"retry");
  catalog.byId.new={};
  assert.equal(win.__dshOpenNativeSession("new"),"selected:new");
  assert.equal(win.__dshOpenNativeSession("old"),"unavailable");
  if (scenario==="remount") flow={};
  doc.visibilityState="hidden"; now=79999; handlers.visibilitychange();
  now=100000; doc.visibilityState="visible";
  if (scenario==="reverse") handlers.visibilitychange(); else win.__dshResume(20001);
  now+=18;
  if (scenario==="both-events") handlers.visibilitychange();
  if (scenario==="reverse") win.__dshResume(20001);
  if (scenario==="dispose") dispose();
  now+=1000;
  if (scenario!=="quiet") flow.notify?.();
  now=101200;
  const tick=timer; timer=null; tick?.();
  assert.equal(requests.length, scenario==="quiet" ? 1 : 0, scenario);
  if (scenario!=="dispose") dispose();
  assert.equal(timer,null);
}
console.log("PASS reconnect lifecycle and native session handoff");
