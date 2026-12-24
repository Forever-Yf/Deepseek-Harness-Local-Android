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

    fun checkEntry(zip: ZipFile, entry: ZipEntry, path: String) {
        if (!path.startsWith("sessions/") || entry.isDirectory) return
        val parts = path.split('/', limit = 5)
        // The engine rejects legacy flat logs in a project, even compressed ones.
        if (parts.size == 3 && (path.endsWith(".jsonl") || path.endsWith(".jsonl.zstd"))) {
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

    /**
     * Feed only log entries to one isolated decoder, before opening any destination.
     * Every log is streamed in full, including the frames after the header. No temporary
     * copy of the user's conversations and no aggregate archive size limit.
     */
    fun validateHeaders(zip: ZipFile, plan: List<Pair<ZipEntry, File>>, node: File?, cacheDir: File?) {
        val logs = plan.asSequence().map { it.first }.filter {
            it.name.startsWith("sessions/") && it.name.count { c -> c == '/' } == 3 &&
                isGeneration(it.name.substringAfterLast('/'))
        }.toList()
        if (logs.isEmpty()) return
        if (node == null || !node.canExecute() || cacheDir == null || !cacheDir.isDirectory) {
            throw DataExport.ImportException("Engine runtime required to verify session logs")
        }
        val root = node.absoluteFile.parentFile?.parentFile ?: throw IOException("Invalid engine path")
        val catalog = root.resolve("lib/node_modules/@deepseek-ai/dsh-session-format-catalog/lib/index.js")
        val builder = ProcessBuilder(node.absolutePath, "--max-old-space-size=96", "--input-type=module",
            "-e", VALIDATE, logs.size.toString(), if (catalog.isFile) catalog.path else "")
            .directory(cacheDir).redirectError(File("/dev/null"))
        builder.environment().apply {
            put("LD_LIBRARY_PATH", "$root/lib:$root/usr/lib")
            put("HOME", cacheDir.path)
            put("TMPDIR", cacheDir.path)
            root.resolve("etc/tls/openssl.cnf").takeIf { it.isFile }?.let { put("OPENSSL_CONF", it.path) }
        }
        val process = builder.start()
        // A stalled decoder must not block the maintenance guard on a full stdin pipe.
        val writer = FutureTask {
            val buffer = ByteArray(64 * 1024)
            DataOutputStream(process.outputStream.buffered()).use { output ->
                for (entry in logs) {
                    val path = entry.name.toByteArray()
                    output.writeInt(path.size)
                    output.writeLong(entry.size)
                    output.write(path)
                    val crc = CRC32()
                    zip.getInputStream(entry).use { input ->
                        var remaining = entry.size
                        while (remaining > 0) {
                            val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                            if (count <= 0) throw IOException(ERROR)
                            output.write(buffer, 0, count)
                            crc.update(buffer, 0, count)
                            remaining -= count
                        }
                        if (input.read() != -1 || crc.value != entry.crc) throw IOException(ERROR)
                    }
                }
            }
        }
        val thread = Thread(writer, "verify-session-logs").apply { isDaemon = true }
        try {
            thread.start()
            if (!process.waitFor(10, TimeUnit.MINUTES)) throw IOException("Session verification timed out")
            if (process.exitValue() != 0 || process.inputStream.bufferedReader().use { it.readText() } != "ok") {
                throw DataExport.ImportException(ERROR)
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
    }

    private const val VALIDATE = """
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
}
for (let i = 0; i < Number(process.argv[1]); i++) {
  const frame = await read(12);
  const size = Number(frame.readBigUInt64BE(4));
  const path = (await read(frame.readUInt32BE(0))).toString('utf8');
  check(Number.isSafeInteger(size) && size > 0);
  const decoder = zlib.createZstdDecompress({params:{[zlib.constants.ZSTD_d_windowLogMax]:25}});
  await pipeline(take(size), decoder, async chunks => {
    let prefix = '', seen = false, ended = false;
    const utf8 = new TextDecoder('utf-8', { fatal: true });
    for await (const chunk of chunks) {
      const text = utf8.decode(chunk, {stream:true});
      if (!seen) {
        const lf = text.indexOf('\n');
        prefix += lf < 0 ? text : text.slice(0, lf);
        check(prefix.length <= 65536);
        if (lf >= 0) { validate(prefix, path); seen = true; }
      }
      if (text.length) ended = text.endsWith('\n');
    }
    check(seen && ended && !utf8.decode() && decoder.bytesWritten === size);
  });
}
check(!pending.length && (await source.next()).done);
process.stdout.write('ok');
"""
}
