/**
 * [dsh-android] turn-rewind 宿主侧插件：撤回/重做所需的权威后端。
 *
 * ## 与上游的关系
 * rc.2 没有任何 rewind/undo 包；session 的 surface 只有 append 与 replace 两种
 * surfaceOp，而人类 transcript 取 append 来源、replace 只喂模型，所以"撤回"
 * **不能**靠遮蔽或截断日志实现。这里走权威路径：`session/fork(atSeq)` 复制到
 * 目标回合之前的前缀，生成子会话；原会话一个字节都不动，随时可回原分支。
 *
 * ## 端点（Typert Gateway，命名空间 turnRewind）
 *   turnRewind/list    列出该会话每个回合的文件变更摘要（来自本地快照）
 *   turnRewind/rewind  撤回：可只改文本（fork），或文本 + 文件回滚
 *
 * ## 幂等与并发
 * 每个 requestId 的结论写入 `rewinds/<requestId>.json`，重放同一 requestId
 * 直接返回原结论（不重复 fork、不重复写文件）。同一会话的 rewind 串行执行
 * （Promise 链），避免两次并发回滚互相覆盖。
 *
 * ## 边界
 * · 只处理 origin!=='subagent' 且 delegationDepth===0 的会话（与 workspace-changes 一致）；
 * · 快照根目录固定在 `$DSH_HOME/turn-rewind`，清理只发生在该目录内；
 * · 还原前逐文件做冲突检测，冲突时**不覆盖**，返回清单交给 UI 决策；
 * · 未记录过快照的历史（插件启用前）如实返回 no-snapshot，不假装能恢复。
 *
 * @module dsh-android-turn-rewind
 */

import fsp from "node:fs/promises";
import { createHash } from "node:crypto";
import path from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import {
  BlobStore, DEFAULT_LIMITS, TurnChanges, detectConflicts, diffTurn,
  forkBoundaryFor, planRewind, readManifests, referencedBlobs, restoreFile, rewindForkFirst,
  turnRow, writeManifest,
} from "./core.js";

/** Cordis 插件名。 */
export const name = "android-turn-rewind";

/** 依赖：会话存储、fs、以及内建 Remote 基类所在包。 */
export const inject = ["sessions", "fs", "sessionPersistence"];

/** 快照根目录名（位于 $DSH_HOME 下）。 */
const ROOT_DIR_NAME = "turn-rewind";
const safeId = (id) => typeof id === "string" && id !== "" && id !== "." && id !== ".."
  && !id.includes("/") && !id.includes("\\") && !id.includes("\0");

/** 解析 engine 根：本文件在 engine/android-plugins/turn-rewind/ 下。 */
const HERE = path.dirname(fileURLToPath(import.meta.url));
const ENGINE_ROOT = path.resolve(HERE, "..", "..");

/**
 * 按绝对路径加载 typert 协议包。
 *
 * ⚠️ 不能用裸包名：插件位于 engine/android-plugins/，不在 node 的解析链上
 * （engine/ 下没有 node_modules），裸名解析必然失败且日志只留一行
 * "failed to import"。fast-mode.mjs 已经踩过同一个坑。
 * @returns {Promise<object>} 模块命名空间。
 */
async function loadTypert() {
  const candidates = [
    path.join(ENGINE_ROOT, "lib", "node_modules", "@deepseek-ai", "dsh-typert-protocol", "lib", "index.js"),
    path.join(ENGINE_ROOT, "node_modules", "@deepseek-ai", "dsh-typert-protocol", "lib", "index.js"),
  ];
  for (const candidate of candidates) {
    try {
      await fsp.access(candidate);
      return await import(pathToFileURL(candidate).href);
    } catch {
      // 试下一个候选。
    }
  }
  throw new Error("turn-rewind: cannot locate @deepseek-ai/dsh-typert-protocol");
}

/** 快照根目录：$DSH_HOME/turn-rewind。 */
function rootDir() {
  const home = process.env.DSH_HOME || "";
  if (home === "") return undefined;
  return path.join(home, ROOT_DIR_NAME);
}

/** 仅顶层会话参与记录。 */
function eligible(session) {
  const header = session.header;
  if (header.cwd === undefined) return undefined;
  if (header.origin === "subagent") return undefined;
  if ((header.delegationDepth ?? 0) > 0) return undefined;
  return header.cwd;
}

/** 业务失败（冻结对象，序列化安全）。 */
function rejected(code, extra) {
  return Object.freeze({ ok: false, error: Object.freeze({ code: code, ...(extra ?? {}) }) });
}

/** 业务成功。 */
function success(value) {
  return Object.freeze({ ok: true, value: Object.freeze(value) });
}

/** 预览和执行共用事件边界和同一份快照。自动回合也有文件，但不能借用前一条人类输入。 */
export function turnPreview(sessionId, events, manifests) {
  const rows = new Map();
  const digest = createHash("sha256").update(JSON.stringify(sessionId));
  let row;
  for (const event of events) {
    const { type, seq, data } = event;
    digest.update(JSON.stringify([seq, type, event.time, data?.turn,
      type === "user/message" || type === "workspace-root/change" ? data : null]));
    if (type === "turn/start") {
      row = { turn: data.turn, startSeq: null, endSeq: seq, userSeqs: [] };
      rows.set(row.turn, row);
    }
    if (!row) continue;
    row.endSeq = seq;
    if (type === "user/message" && data?.source?.kind === "user") {
      row.startSeq ??= seq;
      row.userSeqs.push(seq);
    }
    if (type === "turn/end") row = undefined;
  }
  const byTurn = new Map();
  let valid = true;
  for (const manifest of manifests) {
    digest.update(JSON.stringify(manifest));
    if (!rows.has(manifest.turn) || byTurn.has(manifest.turn)) valid = false;
    byTurn.set(manifest.turn, manifest);
  }
  const previewId = digest.digest("hex");
  const turns = Array.from(rows.values(), (anchor) => {
    // 执行使用整个后缀，不能把路径摘要当作待确认的完整清单。
    const entry = turnRow(anchor.turn, anchor.startSeq, byTurn.get(anchor.turn), Infinity);
    return {
      ...entry, ...anchor, previewId, canReplay: anchor.userSeqs.length === 1,
      incomplete: entry.incomplete || !valid,
    };
  });
  return { previewId, turns, valid };
}

/**
 * 插件体。
 * @param {object} ctx - 宿主上下文。
 */
export async function apply(ctx) {
  const root = rootDir();
  if (root === undefined) {
    ctx.logger.warn("turn-rewind: DSH_HOME is not set; turn snapshots are disabled");
    return;
  }
  const typert = await loadTypert();
  const { TypertRemoteService } = typert;

  /** 会话快照目录。 */
  const sessionDirOf = (sessionId) => path.join(root, sessionId);
  const storeOf = (sessionId) => new BlobStore(sessionDirOf(sessionId), { quotaBytes: DEFAULT_LIMITS.quotaBytes });

  /** 进行中的回合记录。 */
  const active = new Map();
  /** exec → 当次回合，不能让迟到的回执进入下一轮。 */
  const execOwner = new WeakMap();
  /** 每会话串行队列。 */
  const tails = new Map();
  // 在计划核对、分叉和落盘期间跟踪同会话事件。回合可能在两次 await
  // 之间完整开始并结束，单独查询当前是否 running 会漏掉这种变化。
  const revisions = new Map();

  /** 读取会话事件（用于定位目标 seq 与它所属的回合号）。 */
  /**
   * 读一个会话的完整事件日志（含 data）。
   *
   * ⚠️ 不能用 `sessionQuery.listEvents`：它返回的是**轻量记录**
   * （{sessionId, seq, type, time, surface}），没有 `data`，读取
   * `event.data.turn` 会直接抛 "Cannot read properties of undefined"。
   * 这里走 `sessionPersistence` 的只读句柄拿原始事件（含 data），并以
   * seq 作为下标 —— 存储保证事件从 0 连续，所以 index 与 seq 一一对应，
   * 撤回时可以直接 `events[seq]` 定位。
   *
   * @param {string} sessionId - 会话标识。
   * @returns {Promise<Array<object>|undefined>} 事件数组；读不到则 undefined。
   */
  const eventsOf = async (sessionId) => {
    const persistence = ctx.get("sessionPersistence");
    if (persistence !== undefined) {
      try {
        const handle = await persistence.open(sessionId, "read");
        try {
          const slice = await handle.read();
          return slice.events;
        } finally {
          await handle.close();
        }
      } catch (error) {
        ctx.logger.warn("turn-rewind: persistence read failed", error);
      }
    }
    const query = ctx.get("sessionQuery");
    if (query === undefined) return undefined;
    try {
      const records = await query.listEvents(sessionId);
      // 兜底：记录里没有 data 时无法判断来源，宁可报"读不到"也不猜。
      if (!Array.isArray(records) || records.length === 0) return [];
      if (records.every((record) => record !== null && typeof record === "object" && record.data === undefined)) {
        return undefined;
      }
      return records;
    } catch (error) {
      ctx.logger.warn("turn-rewind: query read failed", error);
      return undefined;
    }
  };

  /** 判定会话是否正在跑回合。 */
  const isRunning = (sessionId) => {
    const agents = ctx.get("agents");
    const agent = agents === undefined ? undefined : agents.get(sessionId);
    return agent !== undefined && agent.status === "running";
  };

  /** 串行执行同一会话的操作。 */
  const enqueue = (sessionId, operation) => {
    const previous = tails.get(sessionId) ?? Promise.resolve();
    const result = previous.then(operation, operation);
    const tail = result.then(() => undefined, () => undefined);
    tails.set(sessionId, tail);
    return result.finally(() => {
      if (tails.get(sessionId) === tail) tails.delete(sessionId);
    });
  };

  ctx.on("session/event", (session, event) => {
    const sessionId = session.id;
    if (!safeId(sessionId)) return;
    if (revisions.has(sessionId)) revisions.set(sessionId, true);
    if (event.type === "turn/start") {
      const original = eligible(session);
      if (!original) return;
      const cwd = ctx.get("workingDirectory")?.get(session) ?? original;
      if (!path.isAbsolute(cwd)) return;
      active.set(sessionId, {
        sessionId, turn: event.data.turn, startedAt: event.time, changes: new TurnChanges(cwd),
      });
      return;
    }
    const state = active.get(sessionId);
    if (!state) return;
    if (event.type === "workspace-root/change") {
      active.delete(sessionId);
      return;
    }
    if (event.type !== "turn/end" || state.turn !== event.data.turn) return;
    active.delete(sessionId);
    // 与 list/rewind 共用队列。即使模型很快结束，读取也不会越过尚未发布的快照。
    void enqueue(sessionId, async () => {
      const { changes } = state;
      if (!changes.files.size && !changes.skipped.size && !changes.truncated) return;
      const store = storeOf(sessionId);
      const dir = sessionDirOf(sessionId);
      // 旧版本保存过与本次写入无关的整棵目录。只清理未被任何清单引用的内容，
      // 有清单无法解析时不做清理，也不影响聊天或丢弃已有快照。
      if ((await store.usage()).bytes + changes.bytes > store.quotaBytes) {
        try {
          const existing = await readManifests(dir, true);
          await store.collect(referencedBlobs(existing));
        } catch (error) {
          ctx.logger.warn("turn-rewind: snapshot cleanup skipped", error);
        }
      }
      const diff = await diffTurn({ changes, store });
      await writeManifest(dir, {
        version: 2, sessionId, cwd: changes.cwd, turn: state.turn,
        startedAt: state.startedAt, endedAt: event.time, reason: event.data.reason, ...diff,
      });
    }).catch((error) => ctx.logger.warn("turn-rewind: manifest write failed", error));
  });

  ctx.on("tools/pre-execute", (exec, next) => {
    const state = active.get(exec.agent?.session?.id);
    if (state && exec.host === undefined) execOwner.set(exec, state);
    return next();
  }, { prepend: true });

  // pre-execute 的 next() 可能只完成权限检查。等工具最终结束（包括拒绝、
  // 预检失败、取消）再释放尚无回执的预留，避免误清理正在执行的写操作。
  ctx.on("tools/result", (exec) => {
    execOwner.get(exec)?.changes.finish(exec);
    execOwner.delete(exec);
  });

  // hardssh 的远端键带命名空间，即使远端路径和手机路径同名也不能写本机。
  function localPath(target) {
    const absolute = ctx.fs.processPath(target);
    return target.targetKey === absolute && path.isAbsolute(absolute) ? absolute : undefined;
  }
  for (const operation of ["write", "edit", "delete"]) {
    ctx.on("fs/" + operation + "-intent", async (target, actor, next) => {
      const guard = await next();
      const state = execOwner.get(actor);
      if (state && state === active.get(state.sessionId)) {
        try {
          const file = localPath(target);
          if (file) await state.changes.prepare(actor, file, operation, guard);
          else state.changes.skipped.set(".", "untracked-target");
        } catch (error) {
          state.changes.skipped.set(".", "intent-failed");
          ctx.logger.warn("turn-rewind: intent capture failed", error);
        }
      }
      return guard;
    }, { prepend: true });
  }

  ctx.on("fs/observed", (target, observation, actor) => {
    const state = execOwner.get(actor);
    if (!state || state !== active.get(state.sessionId)) return;
    try {
      const file = localPath(target);
      if (file) state.changes.observed(actor, file, observation);
    } catch (error) {
      state.changes.skipped.set(".", "observation-failed");
      ctx.logger.warn("turn-rewind: observation skipped", error);
    }
  });

  ctx.effect(() => () => {
    active.clear();
  });

  /** 已完成 requestId 的结论（幂等）。 */
  const readReceipt = async (sessionId, requestId) => {
    const file = path.join(sessionDirOf(sessionId), "rewinds", requestId + ".json");
    try {
      return JSON.parse(await fsp.readFile(file, "utf8"));
    } catch {
      return undefined;
    }
  };
  const writeReceipt = async (sessionId, requestId, value) => {
    const dir = path.join(sessionDirOf(sessionId), "rewinds");
    await fsp.mkdir(dir, { recursive: true });
    const target = path.join(dir, requestId + ".json");
    const temp = target + "." + process.pid + "." + Date.now() + ".tmp";
    await fsp.writeFile(temp, JSON.stringify(value, null, 2));
    await fsp.rename(temp, target);
  };

  // 损坏清单不能静默消失，尤其不能令一半的文件移动看起来完整。
  const previewOf = async (sessionId, events) => {
    try {
      const manifests = await readManifests(sessionDirOf(sessionId), true);
      return { ...turnPreview(sessionId, events, manifests), manifests };
    } catch (error) {
      ctx.logger.warn("turn-rewind: unreadable snapshot", error);
      const preview = turnPreview(sessionId, events, []);
      for (const entry of preview.turns) entry.incomplete = true;
      return { ...preview, valid: false, manifests: [] };
    }
  };

  const listTurns = async (request) => {
    const sessionId = request.sessionId;
    if (!safeId(sessionId)) return rejected("bad-request");
    const events = await eventsOf(sessionId);
    if (events === undefined) return rejected("query-unavailable");
    const { previewId, turns } = await previewOf(sessionId, events);
    return success({
      sessionId, previewId, turns,
      usage: await storeOf(sessionId).usage(),
      quotaBytes: DEFAULT_LIMITS.quotaBytes,
    });
  };

  /** 业务实现：撤回。 */
  const rewind = async (request) => {
    const sessionId = request.sessionId;
    const requestId = request.requestId;
    const seq = request.seq;
    const includeFiles = request.includeFiles === true;
    if (!safeId(sessionId)) return rejected("bad-request");
    if (!safeId(requestId)) return rejected("bad-request");
    if (!Number.isSafeInteger(seq) || seq < 0) return rejected("bad-request");

    const cached = await readReceipt(sessionId, requestId);
    if (cached !== undefined) return success({ ...cached, replayed: true });

    // ⚠️ 不能用 `ctx.sessions.get(sessionId)` 判存在：它只返回**当前进程里活着**
    // 的会话对象；一个只是躺在磁盘上、没有被打开的会话（历史会话正是这种）
    // 会拿到 undefined，于是"撤回"永远报 session-not-found。存在性以持久化
    // 存储为准，cwd 也从存储头里读。
    const persistence = ctx.get("sessionPersistence");
    if (persistence === undefined) return rejected("query-unavailable");
    const stored = await persistence.stat(sessionId);
    if (stored === undefined) return rejected("session-not-found");
    if (active.has(sessionId) || isRunning(sessionId)) return rejected("session-busy");

    const events = await eventsOf(sessionId);
    if (events === undefined) return rejected("query-unavailable");
    // 以会话日志里的绝对 seq 定位：调用方（原生与 Web）手里都有消息的 seq，
    // 而 LLM message id 与人类输入的 id 不是同一个概念，容易认错。
    const target = events[seq];
    const source = target === undefined ? undefined : target.data?.source;
    if (target === undefined || target.type !== "user/message" || source === undefined || source.kind !== "user") {
      return rejected("target-not-found");
    }
    // events 数组下标与 seq 一一对应（Session 保证连续），但仍显式校验一次。
    if (events[target.seq] !== target) return rejected("target-not-found");

    const preview = await previewOf(sessionId, events);
    const owner = preview.turns.find((entry) => entry.userSeqs.includes(seq));
    if (!owner) return rejected("target-not-in-turn");
    const turnOfTarget = owner.turn;
    if ((includeFiles || request.previewId !== undefined) && request.previewId !== preview.previewId) {
      return rejected("preview-changed");
    }
    // 对话能切在插话之前，文件只有整轮的旧值。不能删除这轮前面已经完成的工作。
    if (includeFiles && owner.startSeq !== seq) return rejected("partial-turn");
    if (includeFiles && !preview.valid) return rejected("snapshot-incomplete");

    // 切在目标回合开始之前，子会话不继承半开的回合（见 forkBoundaryFor）。
    const boundary = forkBoundaryFor(events, target.seq);
    if (boundary < 0) return rejected("no-prefix");

    // 冲突预检放在 fork 之前：它只读磁盘，不产生任何改动，先拦下来可以省掉
    // 一次注定要撤销的 fork。
    let planned;
    if (includeFiles) {
      let cwd = stored.header.cwd;
      for (const event of events) {
        if (event.type === "workspace-root/change") cwd = event.data.host ? undefined : event.data.cwd;
      }
      if (!cwd) return rejected("no-cwd");
      const plan = planRewind(preview.manifests, turnOfTarget, sessionId);
      const store = storeOf(sessionId);
      const verify = () => detectConflicts({ cwd, plan: plan.plan, store });
      const conflicts = plan.skipped.length ? plan.skipped : await verify();
      if (conflicts.length > 0) {
        return success({
          status: "conflict", turn: turnOfTarget, conflicts,
          turnCount: plan.turns.length, files: { applied: false, restored: [], skipped: conflicts, conflicts },
        });
      }
      const changed = () => revisions.get(sessionId) || active.has(sessionId) || isRunning(sessionId);
      const stillCurrent = async () => {
        if (changed()) return false;
        const latest = await eventsOf(sessionId);
        if (!latest) return false;
        const current = await previewOf(sessionId, latest);
        return current.valid && current.previewId === preview.previewId && !changed();
      };
      if (!await stillCurrent()) return rejected("preview-changed");
      planned = {
        items: plan.plan, conflicts, changed,
        recheck: async () => {
          const changed = await verify();
          if (changed.length) return changed;
          return await stillCurrent() ? [] : [{ path: ".", reason: "preview-changed" }];
        },
        restore: (entry) => restoreFile({ cwd, store, item: entry.item, changed }),
      };
    }

    const controller = ctx.get("sessionController");
    if (controller === undefined) return rejected("fork-unavailable");
    // fork 在还原文件之前（core.rewindForkFirst 的注释说明了为什么顺序不能反）。
    const outcome = await rewindForkFirst({
      plan: planned,
      fork: () => controller.fork({ sessionId: sessionId, atSeq: boundary }),
      restore: planned === undefined ? undefined : planned.restore,
    });
    if (!outcome.ok) {
      const error = outcome.error;
      const code = error && typeof error === "object" && typeof error.code === "string" ? error.code : "fork-failed";
      return rejected(code, { message: error instanceof Error ? error.message : String(error) });
    }
    const forked = outcome.forked;
    const fileResult = outcome.files;
    const value = Object.freeze({
      status: "rewound",
      sessionId: sessionId,
      childSessionId: forked.sessionId,
      turn: turnOfTarget,
      files: Object.freeze({
        applied: fileResult.applied,
        restored: Object.freeze(fileResult.restored),
        skipped: Object.freeze(fileResult.skipped),
        conflicts: Object.freeze(fileResult.conflicts),
      }),
    });
    await writeReceipt(sessionId, requestId, value);
    return success(value);
  };

  /**
   * Remote 服务：手工补上 Typert 描述符（本插件是纯 JS，没有装饰器）。
   */
  class TurnRewindService extends TypertRemoteService {
    /**
     * @param {object} context - cordis 上下文。
     */
    constructor(context) {
      super(context, "turnRewind", { namespace: "turnRewind" });
    }

    /**
     * 列出该会话各回合的文件变更摘要。
     * @param {object} request - {sessionId}。
     * @returns {Promise<object>} 业务结果。
     */
    list(request) {
      return enqueue(request.sessionId, () => listTurns(request));
    }

    /**
     * 撤回指定用户消息及其之后的回合（可选回滚文件）。
     * @param {object} request - {sessionId, requestId, seq, includeFiles?, previewId?}。
     * @returns {Promise<object>} 业务结果。
     */
    rewind(request) {
      return enqueue(request.sessionId, async () => {
        revisions.set(request.sessionId, false);
        try {
          return await rewind(request);
        } finally {
          revisions.delete(request.sessionId);
        }
      });
    }
  }

  // 等价于在两个方法上加 @Remote('list') / @Remote('rewind')：
  // 描述符直接挂在原型上，网关按此发现 src 端点。
  Object.defineProperty(TurnRewindService.prototype, "@deepseek-ai/dsh-typert-protocol/remote-methods", {
    configurable: true,
    value: Object.freeze({
      version: 1,
      methods: Object.freeze([
        Object.freeze({ method: "list", invocation: Object.freeze({ kind: "direct" }) }),
        Object.freeze({ method: "rewind", invocation: Object.freeze({ kind: "direct" }) }),
      ]),
    }),
  });

  ctx.plugin(TurnRewindService);
}