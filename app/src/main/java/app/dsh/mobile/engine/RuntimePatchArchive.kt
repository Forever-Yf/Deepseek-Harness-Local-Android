package app.dsh.mobile.engine

import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Archive local edits before replacing a runtime (#151). The baseline participates in
 * the same rename/rollback transaction as the payload. Archives live outside both
 * engines and all automatic backup sets. They are never loaded as executable code.
 */
internal object RuntimePatchArchive {
    private const val INDEX = ".runtime-fingerprints-v1.gz"
    private const val DIRECTORY = "runtime-patches"
    private val encoder = Base64.getUrlEncoder().withoutPadding()

    fun fingerprint(digest: MessageDigest): String = encoder.encodeToString(digest.digest())

    private fun baseline(root: File, version: String): MutableMap<String, String>? {
        val path = root.resolve(INDEX).toPath()
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) return null
        // An older install or interrupted/corrupt index takes the conservative path.
        return runCatching {
            DataInputStream(GZIPInputStream(Files.newInputStream(path, NOFOLLOW_LINKS)).buffered()).use { input ->
                check(input.readUTF() == version)
                val count = input.readInt()
                check(count in 1..250_000)
                val result = HashMap<String, String>()
                repeat(count) {
                    val name = input.readUTF()
                    val hash = input.readUTF()
                    check(hash.length == 43 && result.put(name, hash) == null)
                }
                check(input.read() == -1)
                result
            }
        }.getOrNull()
    }

    /** Called under the installer lock, before any space checks. */
    fun cleanupPending(privateDir: File) {
        val dir = privateDir.resolve(DIRECTORY).toPath()
        if (Files.isDirectory(dir, NOFOLLOW_LINKS)) Files.deleteIfExists(dir.resolve(".pending"))
    }

    /** Called only after successful extraction and validation, before the first rename. */
    fun prepare(
        root: File,
        staging: File,
        privateDir: File,
        previous: String,
        next: String,
        incoming: Map<String, String>,
        deployedTemplates: Map<String, String> = emptyMap(),
    ): File? {
        val replaced = checkNotNull(staging.list()).toSet()
        check(INDEX !in replaced && incoming.isNotEmpty())
        FileOutputStream(staging.resolve(INDEX)).use { file ->
            DataOutputStream(GZIPOutputStream(file).buffered()).use { output ->
                output.writeUTF(next)
                output.writeInt(incoming.size)
                incoming.forEach { (name, hash) ->
                    output.writeUTF(name)
                    output.writeUTF(hash)
                }
            }
        }
        val original = baseline(root, previous)
        // 599 and earlier have no per-file index. Keep old files differing from the
        // incoming build, including possible upstream differences. Never infer deletions.
        original?.keys?.removeAll { it.substringBefore('/') !in replaced }
        val changed = sortedMapOf<String, String>()
        val skipped = sortedSetOf<String>()
        val sha = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        fun hash(path: Path, copy: OutputStream? = null): String {
            sha.reset()
            Files.newInputStream(path, NOFOLLOW_LINKS).use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read == -1) break
                    sha.update(buffer, 0, read)
                    copy?.write(buffer, 0, read)
                }
            }
            return fingerprint(sha)
        }
        val engine = root.toPath()
        val visitor = object : SimpleFileVisitor<Path>() {
            override fun visitFile(path: Path, attrs: BasicFileAttributes): FileVisitResult {
                val name = engine.relativize(path).toString()
                val expected = if (original != null) original.remove(name) else incoming[name]
                if (!attrs.isRegularFile || '\\' in name) {
                    skipped.add(name) // Never follow links into workspaces or read devices.
                } else {
                    val actual = hash(path)
                    // Hosts deploy these scripts separately from runtime.zip.
                    // Compare exact bytes, never exclude an entire directory.
                    if (actual != expected && (expected != null || actual != deployedTemplates[name])) {
                        changed[name] = actual
                    }
                }
                return FileVisitResult.CONTINUE
            }
        }
        for (name in replaced) {
            val path = engine.resolve(name)
            if (!Files.notExists(path, NOFOLLOW_LINKS)) Files.walkFileTree(path, visitor)
        }
        val deleted = original?.keys?.sorted().orEmpty()
        if (changed.isEmpty() && deleted.isEmpty() && skipped.isEmpty()) return null

        val dir = privateDir.resolve(DIRECTORY)
        Files.createDirectories(dir.toPath())
        check(Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS))
        val temp = dir.resolve(".pending")
        Files.deleteIfExists(temp.toPath())
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            FileOutputStream(temp).use { file ->
                ZipOutputStream(DigestOutputStream(file, digest).buffered()).use { zip ->
                    fun entry(name: String) = zip.putNextEntry(ZipEntry(name).apply { time = 0L })
                    entry("manifest.json")
                    zip.write(JSONObject()
                        .put("source", previous).put("target", next)
                        .put("comparedTo", if (original != null) "installed" else "incoming")
                        .put("deleted", JSONArray(deleted)).put("skipped", JSONArray(skipped))
                        .toString().toByteArray())
                    zip.closeEntry()
                    changed.forEach { (name, expected) ->
                        entry("engine/$name")
                        check(hash(engine.resolve(name), zip) == expected) { "Runtime changed during backup" }
                        zip.closeEntry()
                    }
                    zip.finish()
                    zip.flush()
                    file.fd.sync()
                }
            }
            // Retries of an interrupted swap should not accumulate duplicate archives.
            val saved = dir.resolve("dsh-engine-${fingerprint(digest)}.zip")
            check(temp.renameTo(saved)) { "Could not save runtime differences" }
            return saved
        } finally {
            temp.delete()
        }
    }

    fun list(privateDir: File): List<File> {
        val dir = privateDir.resolve(DIRECTORY)
        if (!Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS)) return emptyList()
        return dir.listFiles().orEmpty().filter {
            it.name.matches(Regex("dsh-engine-[A-Za-z0-9_-]{43}\\.zip")) &&
                Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS)
        }.sortedBy { it.lastModified() }
    }

    /** A single archive opens directly. Multiple migrations are bundled as separate ZIPs. */
    fun export(privateDir: File, output: OutputStream) {
        val archives = list(privateDir)
        check(archives.isNotEmpty())
        if (archives.size == 1) {
            Files.newInputStream(archives.single().toPath(), NOFOLLOW_LINKS).use { it.copyTo(output) }
            return
        }
        ZipOutputStream(output.buffered()).use { zip ->
            zip.setLevel(0)
            for (archive in archives) {
                zip.putNextEntry(ZipEntry(archive.name).apply { time = archive.lastModified() })
                Files.newInputStream(archive.toPath(), NOFOLLOW_LINKS).use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
    }
}
