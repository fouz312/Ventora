package com.vantora.app.runtime

import android.content.Context
import android.system.Os
import com.vantora.app.core.ServiceLocator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

sealed interface RuntimeState {
    object Missing : RuntimeState
    /** percent = -1 when unknown */
    data class Working(val phase: String, val percent: Int) : RuntimeState
    object Ready : RuntimeState
    data class Failed(val message: String) : RuntimeState
}

/**
 * Installs the "Windows runtime pack" (Debian arm64 + box64 + Wine + Xtigervnc) that the
 * 'Build Windows runtime pack' GitHub workflow publishes as a Release of YOUR repository.
 */
object RuntimeManager {
    val state = MutableStateFlow<RuntimeState>(RuntimeState.Missing)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    @Volatile private var cancelled = false

    fun root(ctx: Context) = File(ctx.filesDir, "winrt")
    fun rootfs(ctx: Context) = File(root(ctx), "rootfs")
    private fun marker(ctx: Context) = File(root(ctx), "INSTALLED")
    fun proot(ctx: Context) = File(ctx.applicationInfo.nativeLibraryDir, "libproot.so")
    fun loader(ctx: Context) = File(ctx.applicationInfo.nativeLibraryDir, "libproot-loader.so")
    fun prootAvailable(ctx: Context) = proot(ctx).exists() && loader(ctx).exists()
    fun isInstalled(ctx: Context) = marker(ctx).exists() && File(rootfs(ctx), "opt/wine/bin/wine64").exists()

    fun refresh(ctx: Context) {
        val s = state.value
        if (s is RuntimeState.Missing || s is RuntimeState.Ready) {
            state.value = if (isInstalled(ctx)) RuntimeState.Ready else RuntimeState.Missing
        }
    }

    fun cancel() { cancelled = true }

    fun install(ctx: Context) {
        val app = ctx.applicationContext
        if (job?.isActive == true) return
        cancelled = false
        job = scope.launch {
            try {
                val repo = ServiceLocator.prefs.getString("update_repo", "")?.trim().orEmpty()
                require(repo.matches(Regex("[\\w.-]+/[\\w.-]+"))) { "Enter your GitHub repository (owner/name) in Settings > Updates first." }
                val rootDir = root(app).apply { mkdirs() }
                require(rootDir.usableSpace > 2_500_000_000L) { "Not enough free storage (about 2.5 GB are needed)." }
                val base = "https://github.com/$repo/releases/download/windows-runtime"
                val pack = File(rootDir, "pack.tar.xz")

                state.value = RuntimeState.Working("Checking the release", -1)
                val expected = fetchText("$base/SHA256SUMS.txt").trim().split(Regex("\\s+")).first().lowercase()

                download("$base/windows-runtime-rootfs.tar.xz", pack)

                state.value = RuntimeState.Working("Verifying the download", -1)
                if (sha256(pack) != expected) {
                    pack.delete()
                    error("The download is corrupt (checksum mismatch). Please try again.")
                }

                state.value = RuntimeState.Working("Unpacking", -1)
                val dest = rootfs(app)
                deleteTree(dest)
                dest.mkdirs()
                extract(pack, dest)
                for (d in listOf("tmp", "proc", "sys", "dev", "root")) File(dest, d).mkdirs()
                try { Os.chmod(File(dest, "tmp").path, 0x3FF) } catch (_: Exception) { }
                marker(app).writeText("ok")
                pack.delete()
                state.value = RuntimeState.Ready
            } catch (t: Throwable) {
                state.value = RuntimeState.Failed(t.message ?: t.toString())
            } finally {
                cancelled = false
            }
        }
    }

    fun remove(ctx: Context) {
        val app = ctx.applicationContext
        if (job?.isActive == true) return
        job = scope.launch {
            try {
                state.value = RuntimeState.Working("Removing", -1)
                deleteTree(root(app))
                state.value = RuntimeState.Missing
            } catch (t: Throwable) {
                state.value = RuntimeState.Failed(t.message ?: t.toString())
            }
        }
    }

    // ---------------------------------------------------------------- helpers

    private fun ensureNotCancelled() { if (cancelled) error("Cancelled") }

    private fun fetchText(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000; c.readTimeout = 30000
        if (c.responseCode != 200) error("Could not read $url (HTTP ${c.responseCode}). Did the 'Build Windows runtime pack' workflow publish its release?")
        return c.inputStream.bufferedReader().use { it.readText() }
    }

    private fun download(url: String, out: File) {
        val have = if (out.exists()) out.length() else 0L
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000; c.readTimeout = 30000
        if (have > 0) c.setRequestProperty("Range", "bytes=$have-")
        c.connect()
        val code = c.responseCode
        if (code == 416) return                       // the file is already complete
        if (code != 200 && code != 206) error("Download failed (HTTP $code).")
        val resume = code == 206
        val start = if (resume) have else 0L
        val total = if (c.contentLengthLong > 0) start + c.contentLengthLong else -1L
        FileOutputStream(out, resume).use { fos ->
            c.inputStream.use { ins ->
                val buf = ByteArray(1 shl 16)
                var done = start
                var last = 0L
                while (true) {
                    ensureNotCancelled()
                    val n = ins.read(buf)
                    if (n < 0) break
                    fos.write(buf, 0, n)
                    done += n
                    val now = System.nanoTime()
                    if (now - last > 400_000_000L) {
                        last = now
                        state.value = RuntimeState.Working("Downloading", if (total > 0) (done * 100 / total).toInt() else -1)
                    }
                }
            }
        }
    }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { i ->
            val buf = ByteArray(1 shl 16)
            while (true) { ensureNotCancelled(); val n = i.read(buf); if (n < 0) break; md.update(buf, 0, n) }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun chmod(f: File, mode: Int, dir: Boolean) {
        try { Os.chmod(f.path, (mode and 0x1FF) or (if (dir) 0x1C0 else 0x100)) } catch (_: Exception) { }
    }

    private fun deleteQuiet(f: File) { try { Files.deleteIfExists(f.toPath()) } catch (_: Exception) { } }

    @Suppress("DEPRECATION")
    private fun extract(pack: File, dest: File) {
        val destPath = dest.toPath()
        var files = 0
        TarArchiveInputStream(XZCompressorInputStream(BufferedInputStream(pack.inputStream(), 1 shl 16))).use { tar ->
            while (true) {
                ensureNotCancelled()
                val e = tar.nextTarEntry ?: break
                val name = e.name.trimStart('/').removePrefix("./")
                if (name.isEmpty() || name == ".") continue
                val target = destPath.resolve(name).normalize()
                if (!target.startsWith(destPath)) continue
                val f = target.toFile()
                when {
                    e.isDirectory -> { f.mkdirs(); chmod(f, e.mode, true) }
                    e.isSymbolicLink -> {
                        f.parentFile?.mkdirs(); deleteQuiet(f)
                        try { Os.symlink(e.linkName, f.path) } catch (_: Exception) { }
                    }
                    e.isLink -> {   // hard link: Android does not allow them, so copy the file
                        f.parentFile?.mkdirs(); deleteQuiet(f)
                        val src = destPath.resolve(e.linkName.trimStart('/').removePrefix("./")).normalize().toFile()
                        if (src.isFile) src.copyTo(f, overwrite = true)
                    }
                    e.isFile -> {
                        f.parentFile?.mkdirs(); deleteQuiet(f)
                        FileOutputStream(f).use { out -> tar.copyTo(out) }
                        chmod(f, e.mode, false)
                    }
                    else -> { }     // device nodes and pipes are skipped
                }
                files++
                if (files % 500 == 0) state.value = RuntimeState.Working("Unpacking ($files files)", -1)
            }
        }
    }

    /** Deletes a folder without ever following symbolic links out of it. */
    fun deleteTree(dir: File) {
        val p = dir.toPath()
        if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return
        Files.walkFileTree(p, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.delete(file); return FileVisitResult.CONTINUE
            }
            override fun postVisitDirectory(d: Path, exc: IOException?): FileVisitResult {
                Files.delete(d); return FileVisitResult.CONTINUE
            }
        })
    }
}
