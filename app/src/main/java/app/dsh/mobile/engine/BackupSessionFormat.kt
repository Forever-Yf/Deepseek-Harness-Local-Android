package app.dsh.mobile.engine

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/** Match the Android JSONL backend's project/session layout before committing a restore. */
internal object BackupSessionFormat {
    const val ERROR = "incompatible_session_format"
    private const val ZSTD_MAGIC = 0x28B52FFD
    private val generation = Regex("""session(?:\.v([1-9][0-9]*))?\.jsonl(\.zstd)?""")

    fun isGeneration(filename: String): Boolean {
        val match = generation.matchEntire(filename) ?: return false
        val version = match.groups[1]?.value ?: return true
        return (version.toLongOrNull() ?: Long.MAX_VALUE) <= 9_007_199_254_740_991L
    }

    /** DSH encodes UTF-16 code units, including each half of a supplementary character. */
    fun segment(id: String): String {
        if (id == "." || id == "..") return "~002E".repeat(id.length)
        return buildString {
            for (c in id) {
                if (c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c in "._-") append(c)
                else append('~').append(c.code.toString(16).uppercase().padStart(4, '0'))
            }
        }
    }

    private val escaped = Regex("~([0-9A-F]{4})")

    /** Only accept canonical names. The result is a registry key, never a path component. */
    fun sessionId(folder: String): String? {
        val id = escaped.replace(folder) { it.groupValues[1].toInt(16).toChar().toString() }
        return id.takeIf { it.isNotEmpty() && segment(it) == folder }
    }

    fun flatLog(path: String): Boolean = path.startsWith("sessions/") && path.count { it == '/' } == 2 &&
        (path.endsWith(".jsonl") || path.endsWith(".jsonl.zstd"))

    fun checkEntry(zip: ZipFile, entry: ZipEntry, path: String) {
        if (!path.startsWith("sessions/") || entry.isDirectory) return
        val parts = path.split('/', limit = 5)
        // The engine rejects legacy flat logs in a project, even compressed ones.
        if (flatLog(path)) {
            throw DataExport.ImportException(ERROR)
        }
        if (parts.size < 4) return
        // The reader recognises session.jsonl and canonical positive JS safe integers.
        if (!isGeneration(parts[3])) return

        // One plain generation can break the entire store. A child of a log would
        // create a directory with the same reserved name. Renaming a log is unsafe too.
        if (!parts[3].endsWith(".zstd") || parts.size != 4 || entry.size < 9 ||
            zip.getInputStream(entry).use { DataInputStream(it).readInt() } != ZSTD_MAGIC) {
            throw DataExport.ImportException(ERROR)
        }
    }

    internal class Source(
        val name: String, val size: Long, val crc: Long?, val prefixOnly: Boolean = false, val open: () -> java.io.InputStream,
    )

    fun validateLogs(
        zip: ZipFile, plan: List<Pair<ZipEntry, File>>, node: File?, cacheDir: File?,
        allowMissingAttachments: Boolean, recoverTail: Boolean, relations: SessionRelations? = null,
    ): Map<String, Long> {
        val recovered = mutableMapOf<String, Long>()
        val logs = plan.asSequence().map { it.first }.filter {
            it.name.startsWith("sessions/") && it.name.count { c -> c == '/' } == 3 &&
                isGeneration(it.name.substringAfterLast('/'))
        }.map { entry ->
            val length = if (recoverTail) completePrefix(zip, entry) else entry.size
            if (length < entry.size) recovered[entry.name] = length
            Source(entry.name, length, entry.crc, length < entry.size) { zip.getInputStream(entry) }
        }.toList()
        val needed = inspect(logs, node, cacheDir, relations)
        if (!allowMissingAttachments && needed.isNotEmpty()) {
            val present = plan.mapNotNullTo(hashSetOf()) { (e, _) ->
                e.name.takeIf { !e.isDirectory && BackupAttachments.digest(it) != null }
            }
            SelectedAttachments.checkComplete(needed, present, importing = true)
        }
        return recovered
    }

    // Only after explicit consent: locate complete Zstandard frames by following
    // block sizes. Verify the full archived bytes (including the tail) against
    // the ZIP CRC, then run the normal strict decoder on the proposed prefix.
    // Never modify the archive or attempt to repair invalid JSON or event order.
    // Call only after the entire archived log has passed CRC and decoder validation.
    internal fun isFrameBoundary(zip: ZipFile, entry: ZipEntry, offset: Long): Boolean =
        completePrefix(zip, entry, offset) == offset

    private fun completePrefix(zip: ZipFile, entry: ZipEntry, boundary: Long? = null): Long {
        val crc = CRC32()
        var offset = 0L
        var complete = 0L
        val buffer = ByteArray(65536)
        zip.getInputStream(entry).buffered().use { input ->
            fun byte(): Int {
                val n = input.read()
                if (n < 0) throw java.io.EOFException()
                crc.update(n)
                offset++
                return n
            }
            fun consume(length: Int) {
                var left = length
                while (left > 0) {
                    val n = input.read(buffer, 0, minOf(left, buffer.size))
                    if (n <= 0) throw java.io.EOFException()
                    crc.update(buffer, 0, n)
                    offset += n
                    left -= n
                }
            }
            try {
                while (offset < entry.size) {
                    if (byte() != 0x28 || byte() != 0xb5 || byte() != 0x2f || byte() != 0xfd)
                        throw DataExport.ImportException(ERROR)
                    val flags = byte()
                    if (flags and 24 != 0) throw DataExport.ImportException(ERROR)
                    val single = flags and 32 != 0
                    if (!single) consume(1)
                    val dict = flags and 3
                    consume(if (dict == 3) 4 else dict)
                    val field = flags ushr 6
                    if (field != 0 || single) consume(1 shl field)
                    do {
                        val block = byte() or (byte() shl 8) or (byte() shl 16)
                        val type = (block ushr 1) and 3
                        if (type == 3 || block ushr 3 > 131072) throw DataExport.ImportException(ERROR)
                        consume(if (type == 1) 1 else block ushr 3)
                    } while (block and 1 == 0)
                    if (flags and 4 != 0) consume(4)
                    complete = offset
                    if (boundary != null && offset >= boundary) return offset
                }
            } catch (_: java.io.EOFException) {
                if (complete == 0L) throw DataExport.ImportException(ERROR)
            }
            if (offset != entry.size || input.read() != -1 || crc.value != entry.crc)
                throw DataExport.ImportException(ERROR)
        }
        return complete
    }

    // Stream one physical log at a time. The private result file contains only
    // reference paths and line numbers. Never pipe an unbounded reply back to
    // a process that is still writing its input, or duplicate text in the cache.
    internal fun inspect(
        logs: List<Source>, node: File?, cacheDir: File?, relations: SessionRelations? = null,
    ): Map<String, String> {
        if (logs.isEmpty()) return emptyMap()
        if (node == null || !node.canExecute() || cacheDir == null || !cacheDir.isDirectory) {
            throw DataExport.ImportException("Engine runtime required to verify session logs")
        }
        val root = node.absoluteFile.parentFile?.parentFile ?: throw IOException("Invalid engine path")
        val catalog = root.resolve("lib/node_modules/@deepseek-ai/dsh-session-format-catalog/lib/index.js")
        val result = File.createTempFile("dsh-refs-", ".out", cacheDir)
        try {
            // An application runtime must have the codec. Standalone JVM fixtures can
            // use the v4 structural reader when running with an ordinary host Node.
            val engine = root.resolve("lib/node_modules/@deepseek-ai/dsh/package.json")
            if (engine.isFile && !catalog.isFile && logs.first().crc != null) throw DataExport.ImportException(ERROR)
            val builder = ProcessBuilder(node.absolutePath, "--max-old-space-size=384", "--input-type=module",
                "-e", VALIDATE, logs.size.toString(), if (catalog.isFile) catalog.path else "", result.path,
                if (relations == null) "" else "family")
                .directory(cacheDir).redirectError(File("/dev/null"))
            builder.environment().apply {
                put("LD_LIBRARY_PATH", "$root/lib:$root/usr/lib")
                put("HOME", cacheDir.path)
                put("TMPDIR", cacheDir.path)
                root.resolve("etc/tls/openssl.cnf").takeIf { it.isFile }?.let { put("OPENSSL_CONF", it.path) }
            }
            val process = builder.start()
            val writer = FutureTask {
                val buffer = ByteArray(64 * 1024)
                DataOutputStream(process.outputStream.buffered()).use { output ->
                    for (entry in logs) {
                        val path = entry.name.toByteArray()
                        output.writeInt(path.size)
                        output.writeLong(entry.size)
                        output.write(path)
                        val crc = CRC32()
                        entry.open().use { input ->
                            var remaining = entry.size
                            while (remaining > 0) {
                                val n = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                                if (n <= 0) throw IOException(ERROR)
                                output.write(buffer, 0, n)
                                if (entry.crc != null) crc.update(buffer, 0, n)
                                remaining -= n
                            }
                            if (!entry.prefixOnly && (input.read() != -1 || entry.crc != null && crc.value != entry.crc)) {
                                throw IOException(ERROR)
                            }
                        }
                    }
                }
            }
            val thread = Thread(writer, "verify-session-logs").apply { isDaemon = true }
            try {
                thread.start()
                if (!process.waitFor(10, TimeUnit.MINUTES)) throw IOException("Session verification timed out")
                val reply = process.inputStream.bufferedReader().use { it.readText() }
                if (process.exitValue() != 0 || reply != "ok") {
                    val safe = Regex("""backup_session_(?:invalid|tail):[a-zA-Z0-9~_.-]{1,255}:[0-9]{1,12}""")
                    throw DataExport.ImportException(reply.takeIf(safe::matches) ?: ERROR)
                }
                try {
                    writer.get()
                } catch (_: ExecutionException) {
                    throw DataExport.ImportException(ERROR)
                }
            } finally {
                if (process.isAlive) process.destroyForcibly()
                writer.cancel(true)
                thread.join()
            }
            val references = linkedMapOf<String, String>()
            result.forEachLine { line ->
                val ref = org.json.JSONArray(line)
                if (ref.isNull(0)) {
                    val record = relations ?: throw DataExport.ImportException(ERROR)
                    record.add(logs[ref.getInt(1)].name, ref)
                    return@forEachLine
                }
                val path = ref.getString(0)
                if (BackupAttachments.digest(path) == null) throw DataExport.ImportException(ERROR)
                val source = logs[ref.getInt(1)].name.substringBeforeLast('/').substringAfterLast('/')
                val id = source.takeIf { it.matches(Regex("[a-zA-Z0-9~_.-]{1,255}")) } ?: "unknown"
                references.putIfAbsent(path, "$id:${ref.getLong(2)}")
            }
            return references
        } finally {
            result.delete()
        }
    }

    private const val VALIDATE = """
import fs from 'node:fs';
import zlib from 'node:zlib';
import { pathToFileURL } from 'node:url';
import { pipeline } from 'node:stream/promises';
const catalog = process.argv[2] ? (await import(pathToFileURL(process.argv[2]).href)).sessionFormatCatalog : null;
const source = process.stdin[Symbol.asyncIterator]();
let pending = Buffer.alloc(0);
function check(ok) { if (!ok) throw Error('invalid session'); }
async function* take(left) {
  while (left > 0) {
    if (!pending.length) {
      const item = await source.next();
      check(!item.done);
      pending = item.value;
    }
    const n = Math.min(left, pending.length);
    yield pending.subarray(0, n);
    pending = pending.subarray(n);
    left -= n;
  }
}
async function read(n) {
  const chunks = [];
  for await (const data of take(n)) chunks.push(data);
  return Buffer.concat(chunks);
}
function encode(s) {
  return s.replace(/[^A-Za-z0-9._-]/g, c => '~' + c.charCodeAt(0).toString(16).toUpperCase().padStart(4, '0'));
}
function validate(text, path) {
  const [, project, id, name] = path.split('/');
  const h = JSON.parse(text);
  const version = Number(name.match(/\.v([0-9]+)\./)?.[1] ?? 0);
  if (catalog) {
    const res = catalog.readHeader(h);
    check((res.status === 'current' || res.status === 'migration-required') && res.storedVersion === version);
  } else {
    // Host JVM tests and minimal runtimes without the migration catalog can only admit v4.
    check(version === 4 && h.version === 4 && h.type === 'session' && typeof h.isSeeded === 'boolean' &&
      Number.isSafeInteger(h.createdAt) && h.createdAt >= 0 &&
      Number.isSafeInteger(h.delegationDepth) && h.delegationDepth >= 0);
  }
  check(typeof h.id === 'string' && h.id.length > 0 &&
    (h.id === '.' || h.id === '..' ? '~002E'.repeat(h.id.length) : encode(h.id)) === id);
  if (h.cwd === undefined) check(project === '_no-cwd');
  else {
    check(typeof h.cwd === 'string' && h.cwd.length);
    const key = encode(h.cwd.replace(/[\\/:]+/g, '-')).replace(/^-+/, '') || 'root';
    check(project === '--' + key.slice(0, 251) + '--');
  }
  return catalog ? catalog.createRestore(h, { recovery: 'strict', validation: 'current' }) : null;
}
const dst = process.argv[3] ? fs.openSync(process.argv[3], 'w') : undefined;
let index = 0, line = 1, session = 'unknown';
const emitted = new Set();
function requireObject(path) {
  if (dst === undefined || emitted.has(path)) return;
  const bytes = Buffer.from(JSON.stringify(['attachments/v1/' + path, index, line]) + '\n');
  check(fs.writeSync(dst, bytes) === bytes.length);
  emitted.add(path);
}
function collect(row) {
  // Follow actual serialized content blocks, never arbitrary text, paths,
  // file tool arguments, model reasoning, or literal checksum strings.
  const data = row?.data;
  const messages = row.type === 'user/message' ? [data] :
    row.type === 'agent/inbox/spliced' ? data?.inserted :
    row.type === 'session/title-llm-request' ? data?.messages :
    ['assistant/message','system/message','developer/message','tool/result'].includes(row.type) ? [data?.message] : [];
  function visit(blocks) {
    if (!Array.isArray(blocks)) return;
    for (const block of blocks) {
      if (block?.type === 'tool-result') { visit(block.content); continue; }
      if ((block?.type !== 'file' && block?.type !== 'image') || !block.attachment) continue;
      const ref = block.attachment;
      const id = /^sha256:([a-f0-9]{64})$/.exec(ref.attachmentId)?.[1];
      check(id);
      const key = id.slice(0, 2) + '/' + id;
      if (block.type === 'image') requireObject('objects/' + key);
      else {
        check(typeof ref.name === 'string' && ref.name && ref.name !== '.' && ref.name !== '..' &&
          !/[\/\\\x00-\x1f\x7f]/.test(ref.name));
        requireObject('file-objects/' + key);
        requireObject('files/' + key + '/' + ref.name);
      }
    }
  }
  if (Array.isArray(messages)) for (const message of messages) visit(message?.content);
}

// The backend lists a session by decoding exactly the first physical frame.
// Splitting on LF after decompressing the entire stream would admit a file
// whose header shares a frame with the first event. Such a file is invisible.
async function firstFrame(size) {
  const parts = [];
  let bytes = 0;
  async function part(n) {
    bytes += n;
    check(bytes <= size && bytes <= 512 * 1024);
    const b = await read(n);
    parts.push(b);
    return b;
  }
  const start = await part(5);
  check(start.readUInt32BE() === 0x28b52ffd);
  const flags = start[4], dict = flags & 3, single = flags & 32, field = flags >>> 6;
  check(!(flags & 24));
  await part((single ? 0 : 1) + (dict === 3 ? 4 : dict) + (field || single ? (1 << field) : 0));
  for (;;) {
    const block = (await part(3)).readUIntLE(0,3);
    const kind = (block >>> 1) & 3, n = block >>> 3;
    check(kind !== 3 && n <= 131072);
    await part(kind === 1 ? 1 : n);
    if (block & 1) break;
  }
  if (flags & 4) await part(4);
  const plain = zlib.zstdDecompressSync(Buffer.concat(parts), {
    maxOutputLength: 4 * 65536 + 1, params:{[zlib.constants.ZSTD_d_windowLogMax]:25}
  });
  check(plain.length > 1 && plain.indexOf(10) === plain.length - 1);
  const text = new TextDecoder('utf-8', {fatal:true}).decode(plain.subarray(0,-1));
  check(text.length <= 65536);
  return {text, bytes};
}
function relation(...fields) {
  if (dst === undefined || process.argv[4] !== 'family') return;
  const bytes = Buffer.from(JSON.stringify([null,index,...fields]) + '\n');
  check(fs.writeSync(dst, bytes) === bytes.length);
}
async function inspectLog() {
  const frame = await read(12);
  const size = Number(frame.readBigUInt64BE(4));
  const path = (await read(frame.readUInt32BE(0))).toString('utf8');
  const id = path.split('/')[2];
  session = /^[a-zA-Z0-9~_.-]{1,255}$/.test(id) ? id : 'unknown';
  check(Number.isSafeInteger(size) && size > 0);
  const first = await firstFrame(size);
  const restore = validate(first.text, path);
  const header = JSON.parse(first.text);
  relation('header', header.id, header.createdAt, header.origin === 'subagent' ? header.parentSession : null);
  let count = 1, seeded = header.isSeeded === true;
  const left = size - first.bytes;
  if (left > 0) {
    line = 2;
    const decoder = zlib.createZstdDecompress({params:{[zlib.constants.ZSTD_d_windowLogMax]:25}});
    const utf8 = new TextDecoder('utf-8', {fatal:true});
    await pipeline(take(left), decoder, async chunks => {
      let rest = '';
      for await (const chunk of chunks) {
        const records = (rest + utf8.decode(chunk, {stream:true})).split('\n');
        rest = records.pop();
        for (const record of records) {
          line = ++count;
          const value = JSON.parse(record);
          if (restore) restore.decodeRow(value);
          else check(value && typeof value.type === 'string' && value.seq === count - 2);
          collect(value);
          if (value.type === 'session/end-seed') seeded = false;
          const d = value.data;
          if (!seeded && value.type === 'subagent/catalog' &&
              ['continuable','one-shot','unknown'].includes(d?.mode) &&
              typeof d.childId === 'string' && Number.isSafeInteger(d.childCreatedAt)) {
            relation('catalog', header.id, d.childId, d.childCreatedAt);
          }
        }
        line = count + 1;
      }
      check(!rest.length && !utf8.decode() && decoder.bytesWritten === left);
    });
  }
  line = count;
  if (restore) restore.finish();
}
try {
  for (; index < Number(process.argv[1]); index++) {
    line = 1;
    session = 'unknown';
    await inspectLog();
  }
  check(!pending.length && (await source.next()).done);
  if (dst !== undefined) fs.closeSync(dst);
  process.stdout.write('ok');
} catch (err) {
  const tail = line > 1 && (err.code === 'Z_BUF_ERROR' || /unexpected end|incomplete frame/i.test(err.message));
  const code = tail ? 'backup_session_tail' : 'backup_session_invalid';
  // Do not leak JSON, message bodies, absolute paths or library exception details.
  fs.writeSync(1, code + ':' + session + ':' + line);
  process.exit(1);
}
"""
}
