import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync, mkdtempSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { resolve, join } from "node:path";
import { pathToFileURL } from "node:url";
import { runInNewContext } from "node:vm";

const root = new URL("../../../app/src/main/", import.meta.url);
const asset = path => readFileSync(new URL("assets/android-plugins/" + path, root), "utf8");
const load = (source, env = {}, require = () => ({})) => {
  let entry;
  const window = { ...env.window, __ModuleLoader__: { load: value => { entry = value; } } };
  runInNewContext(source, { ...env, window });
  return { ...entry.factory(require), id: entry.id };
};

const workspace = asset("workspace-directory/client.js");
const owners = ["conversation.hero.workspace", "sidebar.workspaces", "workspace.picker", "workspace.dialogs"]
  .map(prefix => prefix + ".directoryFlow");

function registry() {
  const rows = new Map();
  const register = ({name, inject}, render) => {
    assert(!rows.has(name), "duplicate registration: " + name);
    rows.set(name, props => render({ ...inject?.(), ...props, renderFactorySlot }));
  };
  const renderFactorySlot = (name, props) => rows.get(name)(props);
  return {
    slots: {
      entries: key => rows.has(key) ? [rows.get(key)] : [],
      inject: (name, apply) => { assert(owners.includes(name)); apply(); },
      register, registerFactory: register,
    },
    render: renderFactorySlot, rows,
  };
}

test("#146: Android deploys a single pinned browse surface with a complete client plugin", () => {
  const engine = readFileSync(new URL("java/app/dsh/mobile/engine/EngineConfig.kt", root), "utf8");
  const overlay = engine.replace(/^\s*\|/gm, "");
  for (const id of ["directory-picker", "ui-directory-picker-browse"]) {
    assert(overlay.includes("- id: " + id + "\n  disabled: true"));
  }
  assert(overlay.includes("name: ./android-plugins/workspace-directory/index.js"));
  assert(engine.includes('"workspace-directory" to listOf("package.json", "index.js", "client.js")'));
  const manifest = JSON.parse(asset("workspace-directory/package.json"));
  assert.equal(load(workspace).id, manifest.name);
  assert.match(asset("workspace-directory/index.js"), /export default function apply/);
  for (const kind of ["native", "browse"]) {
    const ctx = registry();
    load(workspace, { __DSH_DIRECTORY_PICKER_BACKEND__: {kind} }).apply(ctx);
    assert.equal(ctx.rows.size, 0, "leave auto picker in control when advertised");
  }
});

test("#146: all workspace entry points forward state and callbacks to Web browse", () => {
  const ctx = registry();
  load(workspace).apply(ctx);
  ctx.slots.registerFactory({name: "directory.browser.web"}, props => props);
  const state = {open: true, busy: false, onPicked() {}, onCancel() {}, onError() {}};
  for (const name of owners) {
    const result = ctx.render(name, state);
    for (const key of Object.keys(state)) assert.equal(result[key], state[key]);
    assert.equal(ctx.render(name, {...state, busy: true}).busy, true);
    assert.equal(ctx.render(name, {...state, open: false}).open, false);
  }
});

// Also run with DSH_NODE_MODULES=<extracted runtime>/lib/node_modules to exercise
// the packaged Cordis service, picker component and workspace visibility check.
const modules = process.env.DSH_NODE_MODULES;
test("#146: DSH 0.4 browse creates, lists, selects and cancels a real directory", {skip: !modules}, async t => {
  const pkg = path => resolve(modules, "@deepseek-ai", path);
  const { Context } = await import(pathToFileURL(pkg("cordis/lib/index.js")));
  const { default: Browse } = await import(pathToFileURL(pkg("dsh-host-directory-picker-browse/lib/index.js")));
  const picker = new Browse(new Context(), {maxEntries: 1000}).capability();
  const parent = mkdtempSync(join(tmpdir(), "dsh-workspace-"));
  t.after(() => rmSync(parent, {recursive: true, force: true}));
  const ctx = {
    ...registry(), effect: fn => fn(),
    locale: {register() {}, bind: () => key => key},
    uiWorkspace: {listDirectory: picker.list, createDirectory: picker.createDirectory},
  };
  const client = name => readFileSync(pkg("dsh-client-ui-" + name + "/lib/client.js"), "utf8");
  load(client("directory-picker-browse"), {}, name => name === "react"
    ? {createElement: (_, props) => props} : {}).apply(ctx);
  const flowSource = runInNewContext(
    client("workspace").match(/const flowSource=(.*?);const browserFlowSource/)[1], {ctx});
  for (const name of owners) assert.equal(flowSource(name).getSnapshot(), false);
  load(workspace).apply(ctx);
  const folder = await ctx.uiWorkspace.createDirectory(parent, "项目 test");
  for (const name of owners) {
    assert.equal(flowSource(name).getSnapshot(), true);
    let picked, closed;
    const props = ctx.render(name, {open: true, onPicked: path => { picked = path; }, onCancel: () => { closed = true; }});
    const listing = await props.listDirectory(parent);
    assert.equal(listing.entries.length, 1);
    props.onOpen(listing.entries[0].path);
    props.onClose();
    assert.equal(picked, folder);
    assert.equal(closed, true);
  }
});

function transcript(count, intersections = true) {
  let changes, viewport, reads = 0;
  const watching = new Set();
  const rows = Array.from({length: count}, () => ({
    nodeType: 1, isConnected: true,
    matches: () => true, closest: () => true, hasAttribute: () => false,
    classList: {contains: () => false},
    querySelectorAll: () => [],
    querySelector() { return this.card; },
    append(card) {
      this.card = card;
      card.remove = () => { delete this.card; };
      card.replaceWith = replacement => this.append(replacement);
    },
    setAttribute() { this.receipt = true; },
    removeAttribute() { this.receipt = false; },
    get __reactFiber$mock() {
      reads++;
      return {memoizedProps: {block: {
        call: {}, args: {command: "shz exec echo test"},
        content: [{type: "text", text: JSON.stringify({exit_code: this.exit ?? 0, timed_out: false})}],
      }}};
    },
  }));
  const document = {
    head: {appendChild() {}},
    getElementById: () => null, querySelector: () => true,
    querySelectorAll: selector => selector === "[data-dsh-receipt]" ? rows.filter(x => x.receipt) : rows,
    createElement: () => ({append(firstChild, lastChild) { Object.assign(this, {firstChild, lastChild}); }}),
  };
  class IntersectionObserver {
    constructor(callback) { viewport = callback; }
    observe(target) { watching.add(target); }
    unobserve(target) { watching.delete(target); }
    disconnect() { watching.clear(); }
  }
  class MutationObserver {
    constructor(callback) { changes = callback; }
    observe() {}
    disconnect() {}
  }
  const dispose = load(asset("chat-perf/client.js"), {
    document, window: intersections ? {IntersectionObserver} : {}, MutationObserver,
  }).apply({});
  return {
    rows, watching, dispose, reads: () => reads,
    visible: (...targets) => viewport(targets.map(target => ({target, isIntersecting: true}))),
    change: record => changes([{removedNodes: [], addedNodes: [], ...record}]),
  };
}

test("#26: 400 turns x 3 Bash cards parse only nearby receipts and release detached rows", () => {
  const app = transcript(1200);
  assert.equal(app.reads(), 0);
  assert.equal(app.watching.size, 1200);
  const [first, second, gone, pending] = app.rows;
  app.visible(first, second);
  assert.equal(app.reads(), 2);
  assert.match(first.card.firstChild.textContent, /退出码 0/);
  first.exit = 1;
  app.change({type: "attributes", target: first});
  assert.match(first.card.firstChild.textContent, /退出码 1/);
  app.change({type: "attributes", target: pending});
  assert.equal(app.reads(), 3);
  gone.isConnected = false;
  app.change({removedNodes: [gone]});
  assert(!app.watching.has(gone));
  app.visible(gone);
  assert.equal(app.reads(), 3);
  gone.isConnected = true;
  app.change({addedNodes: [gone]});
  assert(app.watching.has(gone));
  app.dispose();
  assert.equal(app.watching.size, 0);
  assert.equal(first.card, undefined);
  app.visible(pending);
  assert.equal(app.reads(), 3, "ignore queued notifications after unload");
});

test("#26: no IntersectionObserver preserves synchronous tool receipts", () => {
  const app = transcript(2, false);
  assert.equal(app.reads(), 2);
  assert.match(app.rows[0].card.firstChild.textContent, /Shizuku/);
  app.dispose();
});

test("#26: 1000 streaming updates cause no extra settings scans, a real dialog still gets both checks", () => {
  let changes, dispose, scans = 0, panel;
  const frames = [], timers = [], writes = new Map();
  const document = {
    querySelectorAll() { scans++; return []; },
    querySelector() { scans++; return panel; },
  };
  class MutationObserver {
    constructor(cb) { changes = cb; }
    observe() {}
    disconnect() {}
  }
  const window = {
    innerWidth: 390, innerHeight: 840, addEventListener() {}, removeEventListener() {},
    requestAnimationFrame: cb => frames.push(cb),
    setTimeout: cb => timers.push(cb), clearTimeout() {},
  };
  load(asset("settings-geometry-guard/client.js"), {document, window, MutationObserver})
    .apply({effect: fn => { dispose = fn(); }});
  assert.equal(scans, 2);
  const target = {closest: () => null};
  const token = {nodeType: 1, matches: () => false, querySelector: () => null};
  for (let i = 0; i < 1000; i++) changes([{target, addedNodes: [token]}]);
  assert.equal(frames.length + timers.length, 0);
  assert.equal(scans, 2);
  panel = {
    nodeType: 1, matches: selector => selector.includes("data-shortcut-modal"),
    style: {setProperty: (key, value) => writes.set(key, value)}, setAttribute() {},
    getBoundingClientRect: () => ({height: 240, width: 240, top: 1}),
  };
  changes([{target, addedNodes: [panel]}]);
  changes([{target: panel, type: "attributes"}]);
  assert.equal(frames.length, 1);
  assert.equal(timers.length, 1);
  frames[0]();
  timers[0]();
  assert.equal(scans, 6);
  assert.equal(writes.get("position"), "fixed");
  dispose();
});

test("#127: plugin-disabled storage recovers all three workspace services without moving user data",
  {skip: !modules}, async t => {
    const loadHost = name => import(pathToFileURL(resolve(modules, "@deepseek-ai", name, "lib/index.js")));
    const {Context} = await loadHost("cordis");
    const {parseEntryYaml, applyEntryPatches} = await loadHost("cordis-plugin-include");
    const engine = readFileSync(new URL("java/app/dsh/mobile/engine/EngineConfig.kt", root), "utf8")
      .replace(/^ *\|/gm, "");
    const patch = parseEntryYaml(engine.slice(
      engine.indexOf("- id: session-persistence-jsonl\n"), engine.indexOf("- id: webserver\n")));
    const dir = mkdtempSync(join(tmpdir(), "dsh-storage-"));
    t.after(() => rmSync(dir, {recursive: true, force: true}));
    const customRoot = join(dir, "custom-root");
    const base = ["storage", "storage-json", "storage-domain", "session-persistence-jsonl",
      "workspace", "workspace-controller"].map(id => ({
        id, name: "@deepseek-ai/dsh-" + (id === "workspace-controller" ? "api-" : "") + id,
      }));
    const prior = applyEntryPatches(base, [
      {id: "storage", disabled: true},
      {id: "storage-json", disabled: true, config: {root: customRoot}},
      {id: "workspace", isolate: {workspaceRegistry: "private-space"}},
    ]).data;
    const fixed = applyEntryPatches(prior, patch, message => assert.fail(message)).data;
    assert.equal(fixed.find(row => row.id === "storage-json").config.root, customRoot);
    assert.deepEqual(fixed.find(row => row.id === "workspace").isolate, {});
    const required = ["directoryPickerController", "workspaceRegistry", "workspaceController"];

    async function verify(rows, healthy) {
      const ctx = new Context();
      async function mount(name, config = {}) {
        const pkg = await loadHost(name);
        await ctx.plugin(pkg.default ?? pkg, config).await();
      }
      try {
        await mount("dsh-typert-registry");
        await mount("dsh-api-remote-access");
        await mount("dsh-host-directory-picker-browse");
        for (const row of rows) {
          if (row.disabled) continue;
          // Resolve the two host path expressions in this test's temporary home.
          const config = row.id === "session-persistence-jsonl" ? {root: join(dir, "sessions")}
            : row.id === "workspace-controller" ? {documentsDirectory: dir} : row.config;
          await mount(row.name.split("/")[1], config);
        }
        for (const key of required) assert.equal(!!ctx.get(key), healthy, key);
        if (!healthy) return;
        const picker = ctx.get("directoryPickerController");
        const path = await picker.createDirectory(dir, "project");
        assert((await picker.list(dir)).entries.some(entry => entry.path === path));
        await ctx.get("workspaceRegistry").create(path, "test-workspace");
        assert.match(readFileSync(join(customRoot, "workspace.json"), "utf8"), /test-workspace/);
      } finally {
        await ctx.fiber.dispose();
      }
    }

    await verify(prior, false);
    await verify(fixed, true);
  });
