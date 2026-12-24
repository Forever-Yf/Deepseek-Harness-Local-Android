

import test from "node:test";
import assert from "node:assert/strict";
import fsp from "node:fs/promises";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

import {
  BlobStore, TurnChanges, captureBaseline, detectConflicts, diffTurn, planRewind,
  readManifests, restoreFile, rewindForkFirst, scanTree, writeManifest, sha256, looksBinary,
  forkBoundaryFor, turnRow, LIST_PATH_LIMIT,
} from "../../../app/src/main/assets/android-plugins/turn-rewind/core.js";

/** 建一个临时工作区。 */
async function workspace() {
  const dir = await fsp.mkdtemp(path.join(os.tmpdir(), "turn-rewind-ws-"));
  return dir;
}

/** 建一个临时快照根。 */
async function snapRoot() {
  return await fsp.mkdtemp(path.join(os.tmpdir(), "turn-rewind-snap-"));
}

/** 模拟 DSH 0.4 文件工具真正完成写入后发出的同步 fs/observed 事件。 */
async function observed(file) {
  const stat = await fsp.lstat(file, { bigint: true }).catch((error) => {
    if (error.code === "ENOENT") return null;
    throw error;
  });
  if (!stat) return { kind: "absent" };
  return {
    kind: "present",
    version: [stat.dev, stat.ino, stat.size, stat.mtimeNs, stat.ctimeNs].join(":"),
  };
}

async function change(changes, rel, content) {
  const actor = {};
  const file = path.join(changes.cwd, rel);
  await changes.prepare(actor, file, content === null ? "delete" : "write");
  if (content === null) await fsp.unlink(file);
  else await fsp.writeFile(file, content);
  changes.observed(actor, file, await observed(file));
}

async function record(sessionDir, cwd, turn, mutations, store) {
  const changes = new TurnChanges(cwd);
  for (const [rel, content] of Object.entries(mutations)) await change(changes, rel, content);
  const diff = await diffTurn({ changes, store });
  await writeManifest(sessionDir, { version: 2, sessionId: "s", cwd, turn, ...diff });
  return diff;
}

test("scanTree 跳过 node_modules/.git 与符号链接", async () => {
  const cwd = await workspace();
  await fsp.mkdir(path.join(cwd, "src"), { recursive: true });
  await fsp.writeFile(path.join(cwd, "src", "a.txt"), "a");
  await fsp.mkdir(path.join(cwd, "node_modules", "x"), { recursive: true });
  await fsp.writeFile(path.join(cwd, "node_modules", "x", "index.js"), "x");
  await fsp.mkdir(path.join(cwd, "build"), { recursive: true });
  await fsp.writeFile(path.join(cwd, "build", "out.bin"), "y");
  await fsp.writeFile(path.join(cwd, "outside.txt"), "outside");
  try {
    await fsp.symlink(path.join(cwd, "outside.txt"), path.join(cwd, "link.txt"));
  } catch {
    // Windows 无权限时跳过链接断言。
  }
  const scan = await scanTree(cwd);
  assert.ok(scan.files.has("src/a.txt"));
  assert.equal(scan.files.has("node_modules/x/index.js"), false);
  assert.equal(scan.files.has("build/out.bin"), false);
  assert.equal(scan.files.has("link.txt"), false);
  assert.ok(scan.skipped.some((s) => s.reason === "symlink") || process.platform === "win32");
});

test("自由函数：looksBinary 只按 NUL 判定", () => {
  assert.equal(looksBinary(Buffer.from("hello 世界")), false);
  assert.equal(looksBinary(Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x00, 0x01])), true);
});

test("新建/修改/删除文件都被记入 manifest，并能精确还原", async () => {
  const cwd = await workspace();
  const sessionDir = await snapRoot();
  const store = new BlobStore(sessionDir);
  await fsp.writeFile(path.join(cwd, "keep.txt"), "keep");
  await fsp.writeFile(path.join(cwd, "modify.txt"), "v1");

  const diff = await record(sessionDir, cwd, 1, {
    "modify.txt": "v2", "new.txt": "created", "keep.txt": null,
  }, store);

  const byPath = new Map(diff.files.map((f) => [f.path, f]));
  assert.equal(byPath.get("modify.txt").status, "modified");
  assert.equal(byPath.get("new.txt").status, "created");
  assert.equal(byPath.get("keep.txt").status, "deleted");

  const manifests = await readManifests(sessionDir);
  assert.equal(manifests.length, 1);
  const planned = planRewind(manifests, 1);
  assert.deepEqual(await detectConflicts({ cwd, plan: planned.plan }), []);

  for (const item of planned.plan) {
    const outcome = await restoreFile({ cwd, store, item });
    assert.equal(outcome.ok, true, JSON.stringify(outcome));
  }
  assert.equal(await fsp.readFile(path.join(cwd, "modify.txt"), "utf8"), "v1");
  assert.equal(await fsp.readFile(path.join(cwd, "keep.txt"), "utf8"), "keep");
  assert.equal(fs.existsSync(path.join(cwd, "new.txt")), false);
});

test("二进制文件按字节还原，不经过文本层", async () => {
  const cwd = await workspace();
  const sessionDir = await snapRoot();
  const store = new BlobStore(sessionDir);
  const original = Buffer.from([0x00, 0x01, 0x02, 0xff, 0xfe]);
  await fsp.writeFile(path.join(cwd, "bin.dat"), original);

  await record(sessionDir, cwd, 1, { "bin.dat": Buffer.from([0x09, 0x09]) }, store);
  const manifests = await readManifests(sessionDir);
  assert.equal(manifests[0].files[0].before.binary, true);
  const planned = planRewind(manifests, 1);
  for (const item of planned.plan) assert.equal((await restoreFile({ cwd, store, item })).ok, true);
  assert.deepEqual(await fsp.readFile(path.join(cwd, "bin.dat")), original);
});

test("撤回多个回合时取最早一条 before，而不是最近一条", async () => {
  const cwd = await workspace();
  const sessionDir = await snapRoot();
  const store = new BlobStore(sessionDir);
  await fsp.writeFile(path.join(cwd, "f.txt"), "turn0");

  await record(sessionDir, cwd, 1, { "f.txt": "turn1" }, store);
  await record(sessionDir, cwd, 2, { "f.txt": "turn2" }, store);

  const manifests = await readManifests(sessionDir);
  const planned = planRewind(manifests, 1);
  for (const item of planned.plan) assert.equal((await restoreFile({ cwd, store, item })).ok, true);
  assert.equal(await fsp.readFile(path.join(cwd, "f.txt"), "utf8"), "turn0");
});

test("外部修改被检测为冲突，且不被静默覆盖", async () => {
  const cwd = await workspace();
  const sessionDir = await snapRoot();
  const store = new BlobStore(sessionDir);
  await fsp.writeFile(path.join(cwd, "f.txt"), "base");
  await record(sessionDir, cwd, 1, { "f.txt": "agent" }, store);

  // 回合之后用户在外面又改了一次。
  await fsp.writeFile(path.join(cwd, "f.txt"), "user-edit");

  const manifests = await readManifests(sessionDir);
  const planned = planRewind(manifests, 1);
  const conflicts = await detectConflicts({ cwd, plan: planned.plan });
  assert.equal(conflicts.length, 1);
  assert.equal(conflicts[0].path, "f.txt");
  assert.equal(await fsp.readFile(path.join(cwd, "f.txt"), "utf8"), "user-edit");
});

test("缺快照（插件启用前的历史）如实报 snapshot 缺失，不产生假成功", async () => {
  const cwd = await workspace();
  const sessionDir = await snapRoot();
  const store = new BlobStore(sessionDir);
  await fsp.writeFile(path.join(cwd, "f.txt"), "current");

  const manifests = [{ version: 1, sessionId: "s", turn: 1, files: [
    { path: "f.txt", status: "modified", before: { unavailable: "oversized" }, after: { blob: sha256(Buffer.from("current")), size: 7 } },
  ] }];
  const planned = planRewind(manifests, 1);
  const outcome = await restoreFile({ cwd, store, item: planned.plan[0] });
  assert.equal(outcome.ok, false);
  assert.equal(outcome.reason, "snapshot-oversized");
});

test("blob 缺失时报 blob-missing（不写入空文件）", async () => {
  const cwd = await workspace();
  const sessionDir = await snapRoot();
  const store = new BlobStore(sessionDir);
  await fsp.writeFile(path.join(cwd, "f.txt"), "now");
  const outcome = await restoreFile({
    cwd, store,
    item: { path: "f.txt", target: { blob: "0".repeat(64), size: 3 }, last: null, firstTurn: 1 },
  });
  assert.equal(outcome.ok, false);
  assert.equal(outcome.reason, "blob-missing");
  assert.equal(await fsp.readFile(path.join(cwd, "f.txt"), "utf8"), "now");
});

test("越界路径（../）被拒绝", async () => {
  const cwd = await workspace();
  const sessionDir = await snapRoot();
  const store = new BlobStore(sessionDir);
  const outcome = await restoreFile({
    cwd, store,
    item: { path: "../escape.txt", target: null, last: null, firstTurn: 1 },
  });
  assert.equal(outcome.ok, false);
  assert.equal(outcome.reason, "outside-workspace");
});

test("同一内容只存一份 blob（内容寻址）", async () => {
  const cwd = await workspace();
  const sessionDir = await snapRoot();
  const store = new BlobStore(sessionDir);
  await fsp.writeFile(path.join(cwd, "a.txt"), "same");
  await fsp.writeFile(path.join(cwd, "b.txt"), "same");
  await captureBaseline(cwd, store);
  const usage = await store.usage();
  assert.equal(usage.count, 1);
});

test("单文件超限标记 oversized，不中断其余文件", async () => {
  const cwd = await workspace();
  const sessionDir = await snapRoot();
  const store = new BlobStore(sessionDir);
  await fsp.writeFile(path.join(cwd, "small.txt"), "s");
  await fsp.writeFile(path.join(cwd, "big.bin"), Buffer.alloc(64));
  const scan = await scanTree(cwd, { maxFileBytes: 16 });
  assert.equal(scan.files.get("big.bin").oversized, true);
  assert.equal(scan.files.get("small.txt").oversized, undefined);
});

test("fork 失败时一个文件都不动，撤回不会造成不可见的数据改动", async () => {
  const cwd = await workspace();
  const sessionDir = await snapRoot();
  const store = new BlobStore(sessionDir);
  await fsp.writeFile(path.join(cwd, "f.txt"), "base");
  await record(sessionDir, cwd, 1, { "f.txt": "agent" }, store);

  const manifests = await readManifests(sessionDir);
  const planned = planRewind(manifests, 1);
  let restored = 0;
  const outcome = await rewindForkFirst({
    plan: { items: planned.plan, conflicts: [], restore: async () => { restored += 1; return { ok: true }; } },
    fork: async () => { throw Object.assign(new Error("gateway refused"), { code: "fork-failed" }); },
    restore: async (entry) => { restored += 1; return await restoreFile({ cwd, store, item: entry.item }); },
  });

  assert.equal(outcome.ok, false);
  assert.equal(outcome.error.code, "fork-failed");
  assert.equal(restored, 0, "fork 失败后不应有任何文件被还原");
  assert.equal(await fsp.readFile(path.join(cwd, "f.txt"), "utf8"), "agent");
});

test("撤回先 fork 再还原文件：还原发生在 fork 成功之后", async () => {
  const cwd = await workspace();
  const sessionDir = await snapRoot();
  const store = new BlobStore(sessionDir);
  await fsp.writeFile(path.join(cwd, "f.txt"), "base");
  await record(sessionDir, cwd, 1, { "f.txt": "agent" }, store);

  const order = [];
  const manifests = await readManifests(sessionDir);
  const planned = planRewind(manifests, 1);
  const outcome = await rewindForkFirst({
    plan: { items: planned.plan, conflicts: [] },
    fork: async () => { order.push("fork"); return { sessionId: "child" }; },
    restore: async (entry) => {
      order.push("restore:" + await fsp.readFile(path.join(cwd, "f.txt"), "utf8"));
      return await restoreFile({ cwd, store, item: entry.item });
    },
  });

  assert.equal(outcome.ok, true);
  assert.deepEqual(order, ["fork", "restore:agent"]);
  assert.equal(await fsp.readFile(path.join(cwd, "f.txt"), "utf8"), "base");
});

test("只撤回文本时不碰任何文件", async () => {
  let restored = 0;
  const outcome = await rewindForkFirst({
    plan: undefined,
    fork: async () => ({ sessionId: "child" }),
    restore: async () => { restored += 1; return { ok: true }; },
  });
  assert.equal(outcome.ok, true);
  assert.equal(outcome.files.applied, false);
  assert.equal(restored, 0);
});

/**
 * 按 DSH 实际写日志的顺序造事件：回合之间是 inbox 并入 → turn/start →
 * step/start → 系统消息 → 运行时注入的 user/message → 人类输入。
 * 顺序取自真实会话日志，seq 与下标一一对应。
 */
function turnLog() {
  const events = [];
  const add = (type, extra = {}) => events.push({ seq: events.length, type, ...extra });
  const say = (kind) => add("user/message", { surfaceOp: "append", data: { source: { kind } } });
  add("permission/preset");
  add("sandbox/mode");
  add("approval/policy");            // 2：第一回合的干净前缀到此为止
  add("agent/inbox/spliced");        // 3
  add("turn/start", { data: { turn: 1 } });
  add("agent/inbox/spliced");
  add("step/start");
  add("system/message", { surfaceOp: "append" });
  say("plugin:memory");
  say("user");                       // 9：第一回合的人类输入
  say("runtime-context");
  add("step/end");
  add("turn/end", { data: { reason: { kind: "completed" } } });
  add("session/title");              // 13：第二回合的干净前缀到此为止
  add("agent/inbox/spliced");
  add("turn/start", { data: { turn: 2 } });
  add("step/start");
  say("plugin:memory");
  say("user");                       // 18：第二回合的人类输入
  add("step/end");
  add("step/start");
  say("user");                       // 21：运行中插话（同一回合的第二条人类输入）
  add("step/end");
  add("turn/end", { data: { reason: { kind: "completed" } } });
  return events;
}

test("撤回一个回合的开场输入：分界落在该回合（及其 inbox 并入）之前，子会话不留半开回合", () => {
  const events = turnLog();
  assert.equal(forkBoundaryFor(events, 9), 2);
  assert.equal(forkBoundaryFor(events, 18), 13);
});

test("撤回运行中插话：插话本就在回合中间，分界保持在它之前", () => {
  assert.equal(forkBoundaryFor(turnLog(), 21), 20);
});

test("回合前没有可保留的前缀时退回原来的切法，不产生负分界", () => {
  const events = [
    { seq: 0, type: "turn/start", data: { turn: 1 } },
    { seq: 1, type: "step/start" },
    { seq: 2, type: "user/message", surfaceOp: "append", data: { source: { kind: "user" } } },
  ];
  assert.equal(forkBoundaryFor(events, 2), 1);
});

test("列表行带出每个文件的路径与状态，供撤回预览和改动回看", () => {
  const manifest = {
    turn: 3,
    files: [
      { path: "a.txt", status: "created", before: null, after: { blob: "x", size: 1 } },
      { path: "b.txt", status: "modified", before: { blob: "y" }, after: { unavailable: "oversized" }, incomplete: true },
      { path: "c.txt", status: "deleted", before: { blob: "z" }, after: null },
    ],
  };
  const row = turnRow(3, 7, manifest);
  assert.deepEqual(
    { files: row.files, created: row.created, modified: row.modified, deleted: row.deleted, incomplete: row.incomplete, snapshot: row.snapshot },
    { files: 3, created: 1, modified: 1, deleted: 1, incomplete: true, snapshot: true },
  );
  assert.deepEqual(row.paths, [
    { path: "a.txt", status: "created" },
    { path: "b.txt", status: "modified", incomplete: true },
    { path: "c.txt", status: "deleted" },
  ]);
  // 只带路径与状态，不外泄快照内部的 blob 标识。
  assert.equal(JSON.stringify(row).includes("blob"), false);
});

test("没有快照的回合如实报空，路径列表也为空", () => {
  const row = turnRow(2, 4, undefined);
  assert.equal(row.snapshot, false);
  assert.equal(row.files, 0);
  assert.deepEqual(row.paths, []);
});

test("路径列表有上限，计数仍是全部文件", () => {
  const files = Array.from({ length: LIST_PATH_LIMIT + 5 }, (_, i) => ({ path: "f" + i, status: "modified" }));
  const row = turnRow(1, 0, { turn: 1, files });
  assert.equal(row.files, LIST_PATH_LIMIT + 5);
  assert.equal(row.paths.length, LIST_PATH_LIMIT);
});

test("回合之间和回合内都不能把其他会话或外部程序的写入当成本轮文件", async () => {
  const cwd = await workspace();
  const store = new BlobStore(await snapRoot());
  const first = new TurnChanges(cwd);
  const second = new TurnChanges(cwd);
  await change(first, "mine", "one");
  await change(second, "other", "two");
  const unconfirmed = path.join(cwd, "failed");
  await first.prepare({}, unconfirmed, "write");
  await fsp.writeFile(unconfirmed, "external");
  // 不同工具实例的观察回执不能确认上一个实例的失败写入。
  first.observed({}, unconfirmed, await observed(unconfirmed));
  await fsp.writeFile(path.join(cwd, "external"), "outside");
  const diff = await diffTurn({ changes: first, store });
  assert.deepEqual(diff.files.map((file) => file.path), ["mine"]);
  const planned = planRewind([{ version: 2, sessionId: "s", cwd, turn: 1, ...diff }], 1, "s");
  const outcome = await restoreFile({ cwd, store, item: planned.plan[0] });
  assert.equal(outcome.action, "deleted");
  assert.deepEqual((await fsp.readdir(cwd)).sort(), ["external", "failed", "other"]);
});

test("目录扫描截断时，排在截断边界后的旧文件不能被判成新增", async () => {
  const cwd = await workspace();
  const store = new BlobStore(await snapRoot());
  for (const name of ["a", "b", "c"]) await fsp.writeFile(path.join(cwd, name), name);
  const baseline = await captureBaseline(cwd, store, { maxScanFiles: 2 });
  assert.equal(baseline.truncated, true);
  const changes = new TurnChanges(cwd, { maxScanFiles: 2 });
  await change(changes, "a", null);
  const diff = await diffTurn({ changes, store, baseline });
  assert.deepEqual(diff.files.map(({ path, status }) => [path, status]), [["a", "deleted"]]);
  assert.deepEqual((await diffTurn({ baseline, cwd, store })).files, []);
  assert.equal(await fsp.readFile(path.join(cwd, "c"), "utf8"), "c");
});

test("v1 扫描快照保留可查看，但 force 也不能执行旧的删除计划", async () => {
  const cwd = await workspace();
  const store = new BlobStore(await snapRoot());
  const file = path.join(cwd, "old");
  await fsp.writeFile(file, "outside");
  const legacy = { version: 1, turn: 1, files: [
    { path: "old", status: "created", before: null, after: { blob: sha256(Buffer.from("outside")), size: 7 } },
  ] };
  const row = turnRow(1, 3, legacy);
  assert.equal(row.files, 1);
  assert.equal(row.incomplete, true);
  const { plan } = planRewind([legacy], 1);
  const conflicts = await detectConflicts({ cwd, plan });
  assert.equal(conflicts[0].reason, "snapshot-unverified");
  assert.equal((await restoreFile({ cwd, store, item: plan[0] })).ok, false);
  const outcome = await rewindForkFirst({
    plan: { items: plan, conflicts }, force: true,
    fork: async () => ({ sessionId: "child" }),
    restore: () => assert.fail("不能执行旧删除计划"),
  });
  assert.equal(outcome.files.applied, false);
  assert.equal(await fsp.readFile(file, "utf8"), "outside");
});

test("工具回执后、回合结束前的外部写入不会被记录；中途交错写入也会跳过", async () => {
  const cwd = await workspace();
  const store = new BlobStore(await snapRoot());
  const changes = new TurnChanges(cwd);
  for (const rel of ["after", "between"]) {
    await change(changes, rel, "first");
    await fsp.writeFile(path.join(cwd, rel), "external");
  }
  await change(changes, "between", "second");
  const diff = await diffTurn({ changes, store });
  assert.deepEqual(diff.files, []);
  assert.deepEqual(diff.skipped.map((skip) => skip.reason).sort(), ["changed-during-turn", "interleaved-write"]);
});

test("跨回合遇到外部修改时不跨越恢复，换工作区、会话 ID 不一致也拒绝", async () => {
  const cwd = await workspace();
  const dir = await snapRoot();
  const store = new BlobStore(dir);
  await record(dir, cwd, 1, { note: "v1" }, store);
  await fsp.writeFile(path.join(cwd, "note"), "external");
  await record(dir, cwd, 2, { note: "v2" }, store);
  const manifests = await readManifests(dir);
  assert.equal(planRewind(manifests, 1, "s").plan[0].blocked, "interleaved-write");
  assert.equal(planRewind(manifests, 2, "other").plan[0].blocked, "snapshot-unverified");
  const { plan } = planRewind(manifests, 2, "s");
  assert.equal((await detectConflicts({ cwd: await workspace(), plan }))[0].reason, "workspace-changed");
  assert.equal((await restoreFile({ cwd, store, item: plan[0] })).ok, true);
  assert.equal(await fsp.readFile(path.join(cwd, "note"), "utf8"), "external");
});

test("fork 期间同名文件被替换，即使内容相同也绝不删除", async () => {
  const cwd = await workspace();
  const dir = await snapRoot();
  const store = new BlobStore(dir);
  const file = path.join(cwd, "note");
  await record(dir, cwd, 1, { note: "v1" }, store);
  const { plan } = planRewind(await readManifests(dir), 1);
  assert.deepEqual(await detectConflicts({ cwd, plan }), []);
  const result = await rewindForkFirst({
    plan: { items: plan, conflicts: [] },
    fork: async () => {
      await fsp.rename(file, file + ".old");
      await fsp.writeFile(file, "v1");
      return { sessionId: "child" };
    },
    restore: ({ item }) => restoreFile({ cwd, store, item }),
  });
  assert.equal(result.files.applied, false);
  assert.equal(result.files.skipped[0].reason, "changed-after-turn");
  assert.equal(await fsp.readFile(file, "utf8"), "v1");
});

test("并发写入多个 BlobStore 时也要遵守会话配额，已存内容可以继续复用", async () => {
  const dir = await snapRoot();
  const left = new BlobStore(dir, { quotaBytes: 5 });
  const right = new BlobStore(dir, { quotaBytes: 5 });
  const results = await Promise.all([
    left.write(Buffer.from("first")), right.write(Buffer.from("other")),
    left.write(Buffer.from("first")),
  ]);
  assert.equal(results[0].created, true);
  assert.equal(results[1].unavailable, "quota");
  assert.equal(results[2].created, false);
  assert.equal(results[2].hash, results[0].hash);
  assert.deepEqual(await right.usage(), { count: 1, bytes: 5 });
  assert.deepEqual(await left.read(results[0].hash), Buffer.from("first"));
});

test("没有足够配额时不冒充完整快照，也不影响原文件", async () => {
  const cwd = await workspace();
  const dir = await snapRoot();
  const store = new BlobStore(dir, { quotaBytes: 3 });
  await fsp.writeFile(path.join(cwd, "note"), "original");
  const diff = await record(dir, cwd, 1, { note: "new" }, store);
  assert.equal(diff.files[0].before.unavailable, "quota");
  assert.equal(diff.files[0].incomplete, true);
  const { plan } = planRewind(await readManifests(dir), 1);
  assert.equal((await detectConflicts({ cwd, plan }))[0].reason, "snapshot-incomplete");
  assert.equal((await restoreFile({ cwd, store, item: plan[0] })).ok, false);
  assert.equal((await store.usage()).bytes, 0);
  assert.equal(await fsp.readFile(path.join(cwd, "note"), "utf8"), "new");
});

test("被替换的快照内容不能覆盖工作区，损坏清单不能推断删除", async () => {
  const cwd = await workspace();
  const dir = await snapRoot();
  const store = new BlobStore(dir);
  await fsp.writeFile(path.join(cwd, "note"), "before");
  await record(dir, cwd, 1, { note: "after" }, store);
  const manifests = await readManifests(dir);
  const { plan } = planRewind(manifests, 1, "s");
  await fsp.writeFile(path.join(store.blobDir, plan[0].target.blob), "broken");
  assert.equal((await restoreFile({ cwd, store, item: plan[0] })).reason, "blob-invalid");
  manifests[0].files[0].before = null;
  assert.equal(planRewind(manifests, 1, "s").plan[0].blocked, "snapshot-incomplete");
  assert.equal(await fsp.readFile(path.join(cwd, "note"), "utf8"), "after");
});

test("额外目录与不匹配的版本保护不允许归属给本轮", async () => {
  const cwd = await workspace();
  const extra = await workspace();
  const store = new BlobStore(await snapRoot());
  const changes = new TurnChanges(cwd);
  const actor = {};
  for (const file of [path.join(cwd, "existing"), path.join(extra, "other")]) {
    await fsp.writeFile(file, "outside");
    await changes.prepare(actor, file, "edit", { version: "wrong" });
    changes.observed(actor, file, await observed(file));
  }
  const diff = await diffTurn({ changes, store });
  assert.deepEqual(diff.files, []);
  assert.deepEqual(diff.skipped, [{ path: ".", reason: "outside-workspace" }]);
});
