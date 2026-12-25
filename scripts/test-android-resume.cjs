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
  assert.equal(win.__dshInboxTarget(), "");
  assert.equal(win.__dshOpenNativeSession("new"),"retry");
  catalog.byId.new={};
  assert.equal(win.__dshOpenNativeSession("new"),"selected:new");
  assert.equal(win.__dshOpenNativeSession("old"),"unavailable");
  assert.equal(win.__dshInboxTarget(), "new");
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
  assert.equal(win.__dshInboxTarget, undefined);
}
console.log("PASS reconnect lifecycle and native session handoff");

// Exercise the actual bridge with a lost callback followed by a larger batch.
{
  const activity = readFileSync(__dirname + "/../app/src/main/java/app/dsh/mobile/MainActivity.kt", "utf8");
  const method = activity.split("private fun deliverInboxFiles(")[1];
  const source = method.split('val js = """')[1].split('""".trimIndent()')[0];
  const target = method.split('val readTarget = """')[1].split('""".trimIndent()')[0];
  assert(source.includes('$jsText') && source.includes('$jsOwner') && source.includes('$jsIds'));
  for (const tagName of ["DIV", "TEXTAREA"]) {
    const element = {
      tagName, isContentEditable: tagName === "DIV", innerText: "draft", value: "draft",
      getClientRects() { return [1]; }, focus() {}, dispatchEvent() {},
      setRangeText(t, start, end) {
        this.value = this.value.slice(0, start) + t + this.value.slice(end);
      },
    };
    const ctx = {
      Event: class {},
      document: {
        querySelectorAll() { return [element]; },
        createRange() { return { selectNodeContents() {}, collapse() {} }; },
        execCommand(cmd, _, t) {
          assert.equal(cmd, "insertText");
          element.innerText += t;
        },
      },
      window: { getSelection() { return {removeAllRanges(){}, addRange(){}}; } },
    };
    let sessionId = "chat-a";
    ctx.window.localStorage = { getItem: () => JSON.stringify({ sessionId }) };
    const readTarget = () => JSON.parse(JSON.stringify(vm.runInNewContext(target, ctx)));
    assert.deepEqual(readTarget(), ["chat-a", []]);
    const id = path => "id-" + path.split("/").pop();
    const deliver = (paths, owner = sessionId) => vm.runInNewContext(source
      .replace('$jsOwner', () => JSON.stringify(owner))
      .replace('$jsIds', () => JSON.stringify(paths.map(id)))
      .replace('$jsText', () => JSON.stringify(paths.map(p => "[received] " + p).join("\n"))), ctx);
    const a = "/inbox/A.pdf", b = "/inbox/B.pdf";
    for (const batch of [[a], [a], [a, b], [a, b]]) assert.equal(deliver(batch), "ok");
    assert.equal(tagName === "DIV" ? element.innerText : element.value,
      "draft\n[received] " + a + "\n[received] " + b);
    // Lost Android callback, same DOM node backing a different draft.
    element.innerText = element.value = "draft-b";
    sessionId = "chat-b";
    const c = "/inbox/C.pdf";
    assert.deepEqual(readTarget(), ["chat-b", [id(a), id(b)]]);
    assert.equal(deliver([a, b], "chat-a"), "changed");
    const seen = new Set(readTarget()[1]);
    assert.equal(deliver([a, b, c].filter(path => !seen.has(id(path)))), "ok");
    assert.equal(tagName === "DIV" ? element.innerText : element.value,
      "draft-b\n[received] " + c);
    element.focus = () => { sessionId = "chat-c"; };
    assert.equal(deliver(["/inbox/D.pdf"]), "changed");
    assert.equal(tagName === "DIV" ? element.innerText : element.value,
      "draft-b\n[received] " + c);
    ctx.document.querySelectorAll = () => [];
    assert.equal(deliver([a]), "no-input");
  }
  console.log("PASS Web share appends only missing paths when a delivery receipt is lost");
}
