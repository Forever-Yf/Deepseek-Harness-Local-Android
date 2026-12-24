/**
 * [dsh-android] turn-rewind 核心：文件级回合快照与还原（无 cordis 依赖，可单测）。
 *
 * ## 为什么自建文件快照
 * rc.2 运行时**不带 git**（runtime zip 的 bin/ 里没有 git），所以官方
 * dsh-workspace-changes 的 snapshotTree 方案在 Android 上不可用；而它的
 * summary/diff 只活在会话存活期、且不持久化恢复所需内容。撤回要能在重启后
 * 依然可还原，只能自己落盘。
 *
 * ## 快照粒度
 * v2 只记录同一执行上下文内配对的本地文件写意图和成功回执。保存写入前
 * 的字节和回执对应的版本。扫描结果、旧版清单、终端或其他进程的变化
 * 不能证明文件归属，不参与自动回滚。
 *
 * ## 还原语义（撤回第 T 轮及之后）
 * 每个被 T 轮及之后改过的路径取**最早**那条记录的 before 作为目标：
 *   before = null          该文件在 T 轮之前不存在 → 删除
 *   before = {blob,size}   写回该内容
 * 还原前逐文件比对"当前内容 == 该路径最后一次改动后的内容"，不等即冲突，
 * 列出清单而不静默覆盖。
 *
 * @module dsh-android-turn-rewind/core
 */

import fs from "node:fs";
import fsp from "node:fs/promises";
import path from "node:path";
import crypto from "node:crypto";

/** 默认跳过的目录名（构建产物、依赖、缓存、VCS）。 */
export const DEFAULT_SKIP_DIRS = [
  ".git", ".hg", ".svn", "node_modules", ".gradle", "build", "dist", "target",
  "__pycache__", ".dsh", ".venv", "venv", ".cache", ".next", ".turbo",
];

/** 默认上限。 */
export const DEFAULT_LIMITS = {
  maxFileBytes: 1024 * 1024,
  maxScanFiles: 4000,
  maxTurnBytes: 64 * 1024 * 1024,
  quotaBytes: 256 * 1024 * 1024,
};

/**
 * 判断一段字节是否二进制。只看 NUL 字节：GBK 等编码无法用 UTF-8 校验判定，
 * 而 NUL 在文本里几乎不存在。
 * @param {Buffer} buf - 文件字节。
 * @returns {boolean} true 表示二进制。
 */
export function looksBinary(buf) {
  const limit = Math.min(buf.length, 8192);
  for (let i = 0; i < limit; i += 1) if (buf[i] === 0) return true;
  return false;
}

/**
 * 计算字节的 sha256。
 * @param {Buffer} buf - 字节。
 * @returns {string} 十六进制摘要。
 */
export function sha256(buf) {
  return crypto.createHash("sha256").update(buf).digest("hex");
}

/**
 * 规范化相对路径为 POSIX 形式（manifest 跨平台可读）。
 * @param {string} rel - 相对路径。
 * @returns {string} POSIX 形式的相对路径。
 */
function toPosix(rel) {
  return rel.split(path.sep).join("/");
}

/**
 * 判断 child 是否位于 parent 内（含相等）；用于阻止越界还原。
 * @param {string} parent - 已 realpath 的父目录。
 * @param {string} child - 目标路径。
 * @returns {boolean} 是否在内部。
 */
export function isInside(parent, child) {
  const rel = path.relative(parent, child);
  return rel === "" || (!rel.startsWith("..") && !path.isAbsolute(rel));
}

/**
 * 把 errno 收敛成稳定的原因码，避免把带绝对路径的消息写进 manifest。
 * @param {unknown} error - 捕获的异常。
 * @returns {string} 原因码。
 */
export function describeFsError(error) {
  const code = error && typeof error === "object" ? error.code : undefined;
  return typeof code === "string" ? code : "unreadable";
}

// 每个会话只有一个引擎写入。不同回合/请求可能创建多个 BlobStore 实例，
// 检查配额与发布新 blob 必须在同一条队列里进行。
const blobWrites = new Map();
const validHash = (hash) => typeof hash === "string" && /^[a-f0-9]{64}$/.test(hash);

/** 内容寻址 blob 库。 */
export class BlobStore {
  /**
   * @param {string} root - 会话快照根目录（其下建 blobs/）。
   * @param {{quotaBytes?: number}} [options] - 配额。
   */
  constructor(root, options = {}) {
    this.root = root;
    this.blobDir = path.join(root, "blobs");
    this.quotaBytes = options.quotaBytes ?? DEFAULT_LIMITS.quotaBytes;
  }

  /**
   * 读取一个 blob。
   * @param {string} hash - sha256。
   * @returns {Promise<Buffer|null>} blob 字节；缺失返回 null。
   */
  async read(hash) {
    if (!validHash(hash)) return null;
    try {
      return await fsp.readFile(path.join(this.blobDir, hash));
    } catch (error) {
      if (error && error.code === "ENOENT") return null;
      throw error;
    }
  }

  /**
   * 写入一个 blob（幂等：同内容同 hash 只存一次）。
   * @param {Buffer} buf - 内容。
   * @returns {Promise<object>} 配额不足时返回 unavailable，不淘汰仍有引用的快照。
   */
  async write(buf) {
    return (await this.writeMany([buf]))[0];
  }

  // 一批写入只统计一次目录。在数千个快照的会话中避免反复全量 stat。
  async writeMany(buffers) {
    if (buffers.length === 0) return [];
    const key = path.resolve(this.blobDir);
    const previous = blobWrites.get(key) ?? Promise.resolve();
    const write = previous.then(async () => {
      let { bytes } = await this.usage();
      const results = [];
      for (const buf of buffers) {
        const result = await this.writeUnderLock(buf, bytes);
        if (result.created) bytes += result.bytes;
        results.push(result);
      }
      return results;
    });
    const tail = write.catch(() => {});
    blobWrites.set(key, tail);
    try {
      return await write;
    } finally {
      if (blobWrites.get(key) === tail) blobWrites.delete(key);
    }
  }

  async writeUnderLock(buf, bytes) {
    const hash = sha256(buf);
    const target = path.join(this.blobDir, hash);
    if (fs.existsSync(target)) return { hash, created: false, bytes: buf.length };
    if (buf.length > this.quotaBytes - bytes) return { created: false, bytes: 0, unavailable: "quota" };
    await fsp.mkdir(this.blobDir, { recursive: true });
    const temp = path.join(this.blobDir, "." + crypto.randomUUID() + ".tmp");
    try {
      await fsp.writeFile(temp, buf, { flag: "wx" });
      await fsp.rename(temp, target);
    } finally {
      await fsp.rm(temp, { force: true });
    }
    return { hash, created: true, bytes: buf.length };
  }

  /**
   * 统计当前 blob 库占用。
   * @returns {Promise<{bytes: number, count: number}>} 占用字节与文件数。
   */
  async usage() {
    let bytes = 0;
    let count = 0;
    let names;
    try {
      names = await fsp.readdir(this.blobDir);
    } catch (error) {
      if (error && error.code === "ENOENT") return { bytes: 0, count: 0 };
      throw error;
    }
    for (const entry of names) {
      if (entry.startsWith(".")) continue;
      try {
        const stat = await fsp.stat(path.join(this.blobDir, entry));
        if (!stat.isFile()) continue;
        bytes += stat.size;
        count += 1;
      } catch (error) {
        if (error.code !== "ENOENT") throw error;
      }
    }
    return { bytes, count };
  }

  /**
   * 清理未被任何 manifest 引用的 blob（只在本会话目录内）。
   * @param {Set<string>} referenced - 被引用的 hash 集合。
   * @returns {Promise<{removed: number, freedBytes: number}>} 清理结果。
   */
  async collect(referenced) {
    let removed = 0;
    let freedBytes = 0;
    let names;
    try {
      names = await fsp.readdir(this.blobDir);
    } catch (error) {
      if (error && error.code === "ENOENT") return { removed, freedBytes };
      throw error;
    }
    for (const entry of names) {
      if (!validHash(entry) || referenced.has(entry)) continue;
      const target = path.join(this.blobDir, entry);
      try {
        const stat = await fsp.stat(target);
        await fsp.unlink(target);
        removed += 1;
        freedBytes += stat.size;
      } catch {
        // 已被并发删除：忽略。
      }
    }
    return { removed, freedBytes };
  }
}

/**
 * 扫描目录树，产出相对路径到元数据的映射。符号链接**不跟随**（记为 skipped），
 * 这样还原时不会因为链接指向工作区外而写坏别处文件。
 * @param {string} dir - 已存在的根目录。
 * @param {{skipDirs?: readonly string[], maxScanFiles?: number, maxFileBytes?: number}} [options] - 扫描上限。
 * @returns {Promise<{files: Map<string, object>, skipped: Array<object>, truncated: boolean, scanned: number}>} 扫描结果。
 */
export async function scanTree(dir, options = {}) {
  const skipDirs = new Set(options.skipDirs ?? DEFAULT_SKIP_DIRS);
  const maxScanFiles = options.maxScanFiles ?? DEFAULT_LIMITS.maxScanFiles;
  const maxFileBytes = options.maxFileBytes ?? DEFAULT_LIMITS.maxFileBytes;
  const files = new Map();
  const skipped = [];
  let truncated = false;
  const stack = [""];
  while (stack.length > 0) {
    const rel = stack.pop();
    if (rel === undefined) break;
    const abs = rel === "" ? dir : path.join(dir, rel);
    let entries;
    try {
      entries = await fsp.readdir(abs, { withFileTypes: true });
    } catch (error) {
      skipped.push({ path: toPosix(rel || "."), reason: describeFsError(error) });
      continue;
    }
    entries.sort((a, b) => (a.name < b.name ? -1 : a.name > b.name ? 1 : 0));
    for (const entry of entries) {
      const childRel = rel === "" ? entry.name : path.join(rel, entry.name);
      const childAbs = path.join(dir, childRel);
      if (entry.isDirectory()) {
        if (skipDirs.has(entry.name)) continue;
        stack.push(childRel);
        continue;
      }
      if (entry.isSymbolicLink()) {
        skipped.push({ path: toPosix(childRel), reason: "symlink" });
        continue;
      }
      if (!entry.isFile()) {
        skipped.push({ path: toPosix(childRel), reason: "not-regular-file" });
        continue;
      }
      if (files.size >= maxScanFiles) {
        truncated = true;
        break;
      }
      let stat;
      try {
        stat = await fsp.stat(childAbs);
      } catch (error) {
        skipped.push({ path: toPosix(childRel), reason: describeFsError(error) });
        continue;
      }
      if (stat.size > maxFileBytes) {
        files.set(toPosix(childRel), { size: stat.size, hash: "", oversized: true });
        continue;
      }
      let buf;
      try {
        buf = await fsp.readFile(childAbs);
      } catch (error) {
        skipped.push({ path: toPosix(childRel), reason: describeFsError(error) });
        continue;
      }
      const info = { size: buf.length, hash: sha256(buf) };
      if (looksBinary(buf)) info.binary = true;
      files.set(toPosix(childRel), info);
    }
    if (truncated) break;
  }
  return { files, skipped, truncated, scanned: files.size };
}

/**
 * 建立一回合的基线：扫描 + 把可入快照的内容写入 blob 库。
 * @param {string} cwd - 会话工作目录。
 * @param {BlobStore} store - blob 库。
 * @param {object} [options] - 上限。
 * @returns {Promise<object>} 基线。
 */
export async function captureBaseline(cwd, store, options = {}) {
  const maxTurnBytes = options.maxTurnBytes ?? DEFAULT_LIMITS.maxTurnBytes;
  const scan = await scanTree(cwd, options);
  let bytes = 0;
  let cappedByBytes = false;
  for (const [rel, info] of scan.files) {
    if (info.oversized) continue;
    if (bytes >= maxTurnBytes) {
      cappedByBytes = true;
      info.hash = "";
      info.oversized = true;
      continue;
    }
    let buf;
    try {
      // 扫描与读内容之间文件可能被改：以读到的字节为准重算 hash。
      buf = await fsp.readFile(path.join(cwd, rel));
    } catch (error) {
      info.hash = "";
      info.oversized = true;
      scan.skipped.push({ path: rel, reason: describeFsError(error) });
      continue;
    }
    const written = await store.write(buf);
    if (written.unavailable) {
      scan.skipped.push({ path: rel, reason: written.unavailable });
      info.hash = "";
      info.oversized = true;
      cappedByBytes = true;
      continue;
    }
    info.hash = written.hash;
    info.size = buf.length;
    if (looksBinary(buf)) info.binary = true;
    bytes += buf.length;
    if (bytes >= maxTurnBytes) cappedByBytes = true;
  }
  return { files: scan.files, skipped: scan.skipped, truncated: scan.truncated, bytes, cappedByBytes };
}

// 与 0.4 本地 fs/observed 的版本格式一致。未知的远程版本不能匹配。
function localVersion(stat) {
  return [stat.dev, stat.ino, stat.size, stat.mtimeNs, stat.ctimeNs].join(":");
}

function filePath(cwd, rel) {
  if (typeof rel !== "string" || !rel || path.isAbsolute(rel) || path.normalize(rel) !== rel) return undefined;
  const absolute = path.resolve(cwd, rel);
  if (absolute === cwd || !isInside(cwd, absolute)) return undefined;
  return absolute;
}

/** 只把确认不存在的叶子节点视为 absent，错误、符号链接、缺少父目录均不可视为已删除。 */
async function readLocal(cwd, rel, allowMissingParent = false) {
  const absolute = filePath(cwd, rel);
  if (!absolute) throw new Error("outside-workspace");
  const parent = path.dirname(absolute);
  try {
    if (await fsp.realpath(parent) !== parent) throw new Error("symlink-parent");
  } catch (error) {
    // 文件工具可以在不存在的子目录内新建文件。写后要重新核实父目录。
    if (allowMissingParent && error.code === "ENOENT") return null;
    throw error;
  }
  const stat = await fsp.lstat(absolute, { bigint: true }).catch((error) => {
    if (error.code === "ENOENT") return null;
    throw error;
  });
  if (!stat) return null;
  if (!stat.isFile()) throw new Error("not-regular-file");
  const version = localVersion(stat);
  const size = Number(stat.size);
  if (size > DEFAULT_LIMITS.maxFileBytes) return { version, size, unavailable: "oversized" };
  const bytes = await fsp.readFile(absolute);
  if (version !== localVersion(await fsp.lstat(absolute, { bigint: true }))) throw new Error("unstable");
  return { version, size, bytes, blob: sha256(bytes), binary: looksBinary(bytes), mode: Number(stat.mode & 0o777n) };
}

/** 每回合只保存本地文件工具真正操作的目标。未成功写入的意图不归入回合。 */
export class TurnChanges {
  constructor(cwd, options = {}) {
    this.cwd = cwd;
    this.limits = { ...DEFAULT_LIMITS, ...options };
    this.files = new Map();
    this.skipped = new Map();
    this.pending = new WeakMap();
    this.lastWrite = new WeakMap();
    this.bytes = 0;
    this.reserved = 0;
    this.truncated = false;
  }

  // apply_patch 在预检和执行时各询问一次意图。待定内容占用内存，
  // 但只有成功回执才消耗回合预算。替换待定意图或工具失败必须释放预留。
  takePending(actor, absolute) {
    const pending = this.pending.get(actor);
    const intent = pending?.get(absolute);
    if (intent) {
      pending.delete(absolute);
      this.reserved -= intent.reserved;
    }
    return intent;
  }

  finish(actor) {
    this.lastWrite.delete(actor);
    const pending = this.pending.get(actor);
    if (!pending) return;
    for (const intent of pending.values()) this.reserved -= intent.reserved;
    this.pending.delete(actor);
  }

  // 只记第一份旧内容。编辑同一路径时要求每次前后版本首尾相接。
  async prepare(actor, absolute, operation, guard) {
    this.lastWrite.delete(actor);
    if (!path.isAbsolute(absolute) || !isInside(this.cwd, absolute)) {
      this.skipped.set(".", "outside-workspace");
      return;
    }
    const rel = toPosix(path.relative(this.cwd, absolute));
    if (this.skipped.has(rel)) return;
    let pending = this.pending.get(actor);
    if (!pending) this.pending.set(actor, pending = new Map());
    this.takePending(actor, absolute);
    let before;
    try {
      before = await readLocal(this.cwd, rel, true);
    } catch (error) {
      // 无法读取的一端也可能是移动的源文件。不能只记录并撤回另一端。
      this.skipped.set(rel, describeFsError(error));
      return;
    }
    if (guard?.kind === "createIfAbsent" && before !== null) return;
    if (guard?.version !== undefined && guard.version !== before?.version) return;
    if (before === null && operation !== "write") return;
    const reserved = before?.bytes && !this.files.has(rel) ? before.size : 0;
    if (this.bytes + this.reserved + reserved > this.limits.maxTurnBytes) {
      pending.set(absolute, { rel, operation, reserved: 0, unavailable: "turn-limit" });
      return;
    }
    if (before && this.files.has(rel)) delete before.bytes;
    this.reserved += reserved;
    pending.set(absolute, { rel, before, operation, reserved });
  }

  // fs/observed 是同步通知，必须在返回前绑定到本次执行，不能异步重读后猜测。
  observed(actor, absolute, observation) {
    const intent = this.takePending(actor, absolute);
    if (!intent) return;
    const { rel, before, operation } = intent;
    if (observation.kind === "absent") {
      if (operation === "write") return;
    } else if (observation.kind !== "present" || !observation.version || operation === "delete") return;
    if (intent.unavailable) {
      this.truncated = true;
      this.skipped.set(rel, intent.unavailable);
      return;
    }
    const version = observation.kind === "absent" ? null : observation.version;
    const previous = this.files.get(rel);
    if (previous && previous.version !== (before?.version ?? null)) {
      this.skipped.set(rel, "interleaved-write");
      return;
    }
    if (this.files.size >= this.limits.maxScanFiles && !previous) {
      this.truncated = true;
      this.skipped.set(rel, "file-count-limit");
      return;
    }
    // 0.4 在同一 apply_patch 执行中连续通知：目标 write/present，
    // 原件 edit/absent。即使原路径稍后又被工具写入，也先恢复这份原件。
    const moved = operation === "edit" && version === null;
    if (moved && !this.lastWrite.has(actor)) {
      this.skipped.set(rel, "unpaired-move");
      return;
    }
    if (operation === "write") this.lastWrite.set(actor, rel);
    else this.lastWrite.delete(actor);
    if (!previous) this.bytes += intent.reserved;
    this.files.set(rel, { before: previous ? previous.before : before, version, moved: moved || previous?.moved });
  }
}

/** 绝不根据扫描差异推断创建或删除。仅对已确认的写入逐个核对最终状态。 */
export async function diffTurn({ changes, store, baseline }) {
  if (!changes) return { files: [], skipped: baseline?.skipped ?? [], truncated: baseline?.truncated === true };
  const files = [];
  for (const [rel, { before, version, moved }] of changes.files) {
    if (changes.skipped.has(rel)) continue;
    let after;
    try {
      after = await readLocal(changes.cwd, rel);
    } catch (error) {
      changes.skipped.set(rel, describeFsError(error));
      continue;
    }
    if ((after?.version ?? null) !== version) {
      changes.skipped.set(rel, "changed-during-turn");
      continue;
    }
    if (before === null && after === null) continue;
    if (after) delete after.bytes;
    const status = before === null ? "created" : after === null ? "deleted" : "modified";
    const record = { path: rel, status, before, after };
    if (moved) record.moveSource = true;
    if (before?.unavailable || after?.unavailable) record.incomplete = true;
    files.push(record);
  }
  const snapshots = files.filter((file) => file.before?.bytes);
  const written = await store.writeMany(snapshots.map((file) => file.before.bytes));
  for (const [index, file] of snapshots.entries()) {
    delete file.before.bytes;
    if (written[index].unavailable) {
      file.before.unavailable = written[index].unavailable;
      file.incomplete = true;
    }
  }
  const skipped = Array.from(changes.skipped, ([path, reason]) => ({ path, reason }));
  return { files, skipped, truncated: changes.truncated };
}

/** 列表行里随带的文件路径上限；计数始终是全部文件。 */
export const LIST_PATH_LIMIT = 200;

/**
 * 一个回合在 turnRewind/list 里的行：计数，加上前 LIST_PATH_LIMIT 个文件的
 * 路径与状态，供撤回前预览和引擎重启后的改动回看。只带路径与状态，不带快照
 * 内部的 blob 标识。
 * @param {number} turn - 回合号。
 * @param {number} startSeq - 回合开场输入的 seq。
 * @param {object|undefined} manifest - 该回合的 manifest；没有快照时为 undefined。
 * @param {number} pathLimit - 普通摘要限制路径数量，交互确认请求所有路径。
 * @returns {object} 列表行。
 */
export function turnRow(turn, startSeq, manifest, pathLimit = LIST_PATH_LIMIT) {
  const files = manifest === undefined ? [] : (manifest.files ?? []);
  return {
    turn: turn,
    startSeq: startSeq,
    files: files.length,
    created: files.filter((f) => f.status === "created").length,
    modified: files.filter((f) => f.status === "modified").length,
    deleted: files.filter((f) => f.status === "deleted").length,
    incomplete: (manifest !== undefined && (manifest.version !== 2 || manifest.skipped?.length > 0))
      || files.some((f) => f.incomplete === true),
    truncated: manifest !== undefined && manifest.truncated === true,
    snapshot: manifest !== undefined,
    pathsTruncated: files.length > pathLimit,
    skipped: (manifest?.skipped ?? []).map(({ path, reason }) => ({ path, reason })),
    paths: files.slice(0, pathLimit).map((f) => (f.incomplete === true
      ? { path: f.path, status: f.status, incomplete: true }
      : { path: f.path, status: f.status })),
  };
}

/**
 * 把清单写成一个回合的 manifest（原子写）。
 * @param {string} sessionDir - 会话快照根目录。
 * @param {object} manifest - manifest 内容。
 * @returns {Promise<void>} 完成。
 */
export async function writeManifest(sessionDir, manifest) {
  const dir = path.join(sessionDir, "turns");
  await fsp.mkdir(dir, { recursive: true });
  const target = path.join(dir, String(manifest.turn) + ".json");
  const temp = target + "." + process.pid + "." + Date.now() + ".tmp";
  await fsp.writeFile(temp, JSON.stringify(manifest, null, 2));
  await fsp.rename(temp, target);
}

/**
 * 读取一个会话全部 manifest（按 turn 升序）。
 * @param {string} sessionDir - 会话快照根目录。
 * @returns {Promise<Array<object>>} manifest 列表；目录缺失返回空。
 */
export async function readManifests(sessionDir, strict = false) {
  const dir = path.join(sessionDir, "turns");
  let names;
  try {
    names = await fsp.readdir(dir);
  } catch (error) {
    if (error && error.code === "ENOENT") return [];
    throw error;
  }
  const out = [];
  for (const entry of names) {
    if (!entry.endsWith(".json")) continue;
    try {
      out.push(JSON.parse(await fsp.readFile(path.join(dir, entry), "utf8")));
    } catch (error) {
      if (strict) throw error;
      // 半个 manifest（断电）视为不可用：跳过但保留文件供人工排查。
    }
  }
  out.sort((a, b) => a.turn - b.turn);
  return out;
}

/**
 * 撤回某条人类输入时，子会话应继承到哪个事件（含）。
 *
 * DSH 写日志的顺序是：inbox 并入 → `turn/start` → `step/start` → 系统消息 →
 * 运行时注入的 user/message → 人类输入。若只切在"人类输入的前一条"，子会话
 * 会继承一个已开始却没有结束的回合，fork 便按 `forked` 原因替它补上
 * `step/end` / `turn/end`，界面随之出现"回合已分叉"，回合号也平白多出一轮。
 *
 * 因此当目标是所在回合的开场输入时，分界退到这个回合开始之前，并与 DSH 自己
 * 选默认分界的规则（session-controller 的 latestCompletedPrefixBoundary）一致：
 * 上一回合结束后的独立事件保留，遇到 `turn/start`、追加式 user/message 或
 * `agent/inbox/spliced` 即停 —— 已并入收件箱却未执行的输入不能带进子会话。
 * 运行中插话本就位于回合中间，仍切在它之前；回合前没有可保留的前缀时也退回
 * 原切法，不产生负分界。
 *
 * @param {Array<object>} events - 会话完整事件（seq 与下标一一对应）。
 * @param {number} targetSeq - 被撤回的人类输入 seq。
 * @returns {number} 继承到的事件 seq（含）。
 */
export function forkBoundaryFor(events, targetSeq) {
  const fallback = targetSeq - 1;
  let turnStart = -1;
  for (const event of events) {
    if (event.seq >= targetSeq) break;
    if (event.type === "turn/start") turnStart = event.seq;
  }
  if (turnStart < 0) return fallback;
  for (const event of events) {
    if (event.seq <= turnStart) continue;
    if (event.seq >= targetSeq) break;
    if (event.type === "user/message" && event.data?.source?.kind === "user") return fallback;
  }
  let from = 0;
  for (const event of events) {
    if (event.seq >= turnStart) break;
    if (event.type === "turn/end") from = event.seq + 1;
  }
  let boundary = from - 1;
  for (const event of events) {
    if (event.seq < from) continue;
    if (
      event.seq >= turnStart ||
      event.type === "turn/start" ||
      event.type === "agent/inbox/spliced" ||
      (event.type === "user/message" && event.surfaceOp === "append")
    ) break;
    boundary = event.seq;
  }
  return boundary >= 0 ? boundary : fallback;
}

/**
 * 计算"撤回第 targetTurn 轮及之后"的还原计划。
 * @param {Array<object>} manifests - 该会话全部 manifest。
 * @param {number} targetTurn - 目标回合号（含）。
 * @returns {{plan: Array<object>, turns: number[]}} 每路径的目标状态与涉及回合。
 */
export function planRewind(manifests, targetTurn, sessionId) {
  const suffix = manifests.filter((m) => m.turn >= targetTurn);
  const items = new Map();
  const skipped = [];
  const valid = (state) => state === null || (validHash(state?.blob)
    && typeof state.version === "string" && !!state.version && !state.unavailable);
  for (const manifest of suffix) {
    // 0.4 用独立的 edit / write 回执表示移动，没有可持久化的配对 ID。
    // 只要一端遗漏，整个操作范围就不能安全地执行部分恢复。
    if (manifest.skipped?.length) skipped.push(...manifest.skipped);
    else if (manifest.truncated) skipped.push({ path: ".", reason: "snapshot-truncated" });
    for (const file of manifest.files ?? []) {
      const prior = items.get(file.path);
      const item = prior ?? {
        path: file.path, target: file.before, firstTurn: manifest.turn, cwd: manifest.cwd,
      };
      // v1 把整个目录的扫描差异当成了会话改动。保留清单以供查看，禁止执行。
      if (manifest.version !== 2 || !manifest.cwd || (sessionId && manifest.sessionId !== sessionId)) {
        item.blocked = "snapshot-unverified";
      } else if (file.incomplete || !valid(file.before) || !valid(file.after)
        || (file.before === null && file.after === null)
        || file.status !== (file.before === null ? "created" : file.after === null ? "deleted" : "modified")) {
        item.blocked = "snapshot-incomplete";
      } else if (prior && (prior.cwd !== manifest.cwd || prior.last?.version !== file.before?.version
        || prior.last?.blob !== file.before?.blob)) {
        item.blocked = "interleaved-write";
      }
      if (file.moveSource) item.moveSource = true;
      item.last = file.after;
      items.set(file.path, item);
    }
  }
  const plan = [...items.values()].sort((a, b) => String(a.path).localeCompare(String(b.path)));
  if (skipped.length) for (const item of plan) item.blocked ??= "snapshot-incomplete";
  return { plan, turns: suffix.map((m) => m.turn), skipped };
}

/**
 * 撤回的执行顺序：**先 fork 会话，成功之后才动文件**。
 *
 * 顺序是契约的一部分，不能颠倒。fork 是整条链路上最可能失败的一步
 * （会话不存在、网关拒绝、并发写冲突都会让它抛），而还原文件是写磁盘。
 * 旧实现先还原文件再 fork：一旦 fork 失败，用户的文件已经被改回去、会话
 * 却没有分叉——界面报"失败"，实际已经造成了不可见的数据改动；更糟的是
 * 重试时那次自己写回去的内容会被冲突检测当成"回合之后被外部改过"，
 * 于是撤回永远卡在冲突上。
 *
 * 这条规则只靠顺序保证，所以把顺序本身做成可注入依赖的纯流程，测试才
 * 能把它打红（见 core.test.mjs 的「fork 失败时一个文件都不动」与
 * 「撤回先 fork 再还原文件」两例）。
 *
 * @param {object} input - { plan, force, fork, restore }。
 *   plan 为 undefined 表示这次不回滚文件（只撤回文本）。
 * @returns {Promise<object>} { ok: true, forked, files } 或 { ok: false, error }。
 */
export async function rewindForkFirst(input) {
  const plan = input.plan;
  const restore = input.restore;
  let forked;
  try {
    forked = await input.fork();
  } catch (error) {
    // 失败必须就地返回：此时还什么都没写，用户的文件保持原样。
    return { ok: false, error: error };
  }
  const files = { applied: false, restored: [], skipped: [], conflicts: [] };
  if (plan !== undefined) {
    files.conflicts = plan.conflicts;
    if (!files.conflicts.length && plan.recheck) {
      try {
        files.conflicts = await plan.recheck();
      } catch {
        files.conflicts = [{ path: ".", reason: "preview-changed" }];
      }
    }
    const conflicts = new Map(files.conflicts.map((entry) => [entry.path, entry.reason]));
    // 移动的源和目标在清单中可能根本不相邻。先恢复已删除的原件，再处理
    // 覆盖，最后才允许删除新文件。任何一步失败都保留剩下的文件。
    const phase = (item) => item.target === null ? 2 : (item.last === null || item.moveSource) ? 0 : 1;
    const items = [...plan.items].sort((a, b) => phase(a) - phase(b));
    let stopped = conflicts.size > 0;
    for (const item of items) {
      if (plan.changed?.()) stopped = true;
      if (stopped) {
        files.skipped.push({ path: item.path, reason: conflicts.get(item.path) ?? "restore-stopped" });
        continue;
      }
      if (item.target === null && item.last === null) continue; // 新建又删除，已是目标状态。
      const outcome = await restore({ item });
      if (outcome.ok) files.restored.push(outcome);
      else {
        files.skipped.push({ path: outcome.path, reason: outcome.reason ?? outcome.action });
        stopped = true;
      }
    }
    files.applied = files.restored.length > 0;
  }
  return { ok: true, forked: forked, files: files };
}

async function loadTarget(store, target) {
  if (!validHash(target?.blob)) return { reason: "snapshot-incomplete" };
  const blob = await store.read(target.blob);
  if (blob === null) return { reason: "blob-missing" };
  if (sha256(blob) !== target.blob || blob.length !== target.size) return { reason: "blob-invalid" };
  return { blob };
}

/**
 * 还原一个文件到目标状态。
 * @param {object} input - cwd / store / item。
 * @returns {Promise<object>} 单项结果。
 */
export async function restoreFile({ cwd, store, item, changed }) {
  const skip = (reason) => ({ path: item.path, action: "skip", ok: false, reason });
  const absolute = filePath(cwd, item.path);
  if (!absolute) return skip("outside-workspace");
  const { target } = item;
  if (target?.unavailable) return skip("snapshot-" + target.unavailable);
  if (item.blocked) return skip(item.blocked);
  let temp;
  try {
    let blob;
    if (target !== null) {
      const loaded = await loadTarget(store, target);
      if (loaded.reason) return skip(loaded.reason);
      blob = loaded.blob;
    }
    if (!item.cwd || item.cwd !== cwd) return skip("workspace-changed");
    if (target && item.last !== null) {
      temp = path.join(path.dirname(absolute), ".turn-rewind." + crypto.randomUUID() + ".tmp");
      if (await fsp.realpath(path.dirname(temp)) !== path.dirname(temp)) return skip("symlink-parent");
      await fsp.writeFile(temp, blob, { flag: "wx", mode: target.mode });
    }
    // fork 可能很慢。写盘前再次核对，避免用 fork 前的检查结果覆盖期间的修改。
    const reason = await conflictReason(cwd, item);
    if (reason) return skip(reason);
    if (changed?.()) return skip("preview-changed");
    if (target === null) {
      if (!item.last) return skip("snapshot-incomplete");
      fs.unlinkSync(absolute);
      return { path: item.path, action: "deleted", ok: true };
    }
    if (item.last === null) {
      // 恢复被删除的文件时绝不覆盖刚被其他程序新建的同名文件。
      await fsp.writeFile(absolute, blob, { flag: "wx", mode: target.mode });
    } else {
      fs.renameSync(temp, absolute);
      temp = undefined;
    }
    // 核实已经落盘的原件，再允许同一计划清理移动目标。
    if ((await readLocal(cwd, item.path))?.blob !== target.blob) return skip("restore-unverified");
    return { path: item.path, action: "restored", ok: true };
  } catch (error) {
    return skip(describeFsError(error));
  } finally {
    if (temp) await fsp.rm(temp, { force: true }).catch(() => {});
  }
}

async function conflictReason(cwd, item) {
  if (item.blocked) return item.blocked;
  if (!item.cwd || cwd !== item.cwd) return "workspace-changed";
  try {
    const current = await readLocal(cwd, item.path);
    if (current === null && item.last === null) return undefined;
    if (!current || !current.blob || current.blob !== item.last?.blob
      || current.version !== item.last.version) return "changed-after-turn";
  } catch (error) {
    return describeFsError(error);
  }
}

/** 冲突预检是只读的。实际还原时会再核对一次。 */
export async function detectConflicts({ cwd, plan, store }) {
  const conflicts = [];
  for (const item of plan) {
    let reason = await conflictReason(cwd, item);
    if (!reason && store) {
      try {
        await fsp.access(path.dirname(filePath(cwd, item.path)), fs.constants.W_OK);
        if (item.target) reason = (await loadTarget(store, item.target)).reason;
      } catch (error) {
        reason = describeFsError(error);
      }
    }
    if (reason) conflicts.push({ path: item.path, reason });
  }
  return conflicts;
}

/**
 * 汇总 manifest 里引用的全部 blob（用于 GC）。
 * @param {Array<object>} manifests - manifest 列表。
 * @returns {Set<string>} 被引用的 hash。
 */
export function referencedBlobs(manifests) {
  const set = new Set();
  for (const manifest of manifests) {
    for (const file of manifest.files ?? []) {
      for (const state of [file.before, file.after]) {
        if (state && typeof state.blob === "string" && state.blob !== "") set.add(state.blob);
      }
    }
  }
  return set;
}