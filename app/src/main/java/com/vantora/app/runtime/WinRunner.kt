package com.vantora.app.runtime

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.system.Os
import androidx.core.content.ContextCompat
import com.vantora.app.vm.VmController
import com.vantora.app.vm.VmRuntime
import com.vantora.app.vm.VmService
import com.vantora.app.vm.VmState
import kotlinx.coroutines.delay
import java.io.File

/**
 * Runs one Windows program with Wine (translated by box64) inside the Debian runtime, started through proot.
 * The screen is an Xtigervnc server; its unix socket is shown by the same viewer the virtual computer uses.
 */
object WinRunner {
    data class Request(val uri: String?, val fileName: String, val args: String, val env: String)

    @Volatile var pending: Request? = null
    @Volatile private var process: Process? = null

    val isRunning: Boolean get() = process?.isAlive == true

    /** Called from the UI. Returns an error message, or null when the session is starting. */
    fun start(ctx: Context, req: Request): String? {
        if (!RuntimeManager.isInstalled(ctx)) return "Install the Windows runtime first (Windows tab)."
        if (!RuntimeManager.prootAvailable(ctx)) return "This APK does not contain proot. Run the 'Build proot for Android' workflow, then rebuild the app."
        if (VmRuntime.isBusy) return "Another session is running. Shut it down first."
        pending = req
        VmRuntime.state.value = VmState.Idle
        ContextCompat.startForegroundService(ctx, Intent(ctx, VmService::class.java).putExtra("wine", true))
        VmController.openDisplay(ctx)
        return null
    }

    fun stop() {
        try { process?.destroy() } catch (_: Exception) { }
    }

    private fun pidOf(p: Process): Int = if (Build.VERSION.SDK_INT >= 33) p.pid().toInt() else 0

    /** Runs inside VmService until the session ends. */
    suspend fun run(ctx: Context) {
        val app = ctx.applicationContext
        VmRuntime.state.value = VmState.Starting
        var p: Process? = null
        try {
            val req = pending ?: error("Nothing to run")
            val root = RuntimeManager.root(app)
            val rootfs = RuntimeManager.rootfs(app)

            // 1) copy the program (read through the Storage Access Framework) into the Linux system
            val progDir = File(rootfs, "root/programs").apply { mkdirs() }
            val localName = req.fileName.replace(Regex("[^A-Za-z0-9._-]"), "_")
            val uri = req.uri ?: error("No file to run")
            app.contentResolver.openInputStream(Uri.parse(uri))?.use { i ->
                File(progDir, localName).outputStream().use { o -> i.copyTo(o) }
            } ?: error("Cannot read the program. Open Files and reconnect it.")

            // 2) install the start script
            val script = File(rootfs, "root/winrun.sh")
            app.assets.open("winrun.sh").use { i -> script.outputStream().use { o -> i.copyTo(o) } }
            try { Os.chmod(script.path, 0x1ED) } catch (_: Exception) { }

            // 3) start proot
            val tmp = File(root, "tmp").apply { mkdirs() }
            val sock = File(rootfs, "tmp/vnc.sock").also { it.delete() }
            val log = File(root, "session.log").also { it.writeText("") }
            val extraEnv = req.env.split(';', '\n').map { it.trim() }.filter { Regex("^[A-Za-z_][A-Za-z0-9_]*=.*").matches(it) }
            val extraArgs = req.args.split(' ').filter { it.isNotBlank() }
            val cmd = listOf(
                RuntimeManager.proot(app).path, "-0", "--kill-on-exit", "--link2symlink", "--sysvipc",
                "-r", rootfs.path, "-b", "/dev", "-b", "/proc", "-b", "/sys", "-w", "/root",
                "/usr/bin/env", "-i", "HOME=/root", "TERM=xterm", "LANG=C.UTF-8",
                "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
                "VANTORA_W=1280", "VANTORA_H=720"
            ) + extraEnv + listOf("/bin/bash", "/root/winrun.sh", localName) + extraArgs

            val pb = ProcessBuilder(cmd)
            pb.directory(root)
            pb.redirectErrorStream(true)
            pb.redirectOutput(ProcessBuilder.Redirect.appendTo(log))
            val env = pb.environment()
            env["PROOT_LOADER"] = RuntimeManager.loader(app).path
            env["PROOT_TMP_DIR"] = tmp.path
            env["PROOT_NO_SECCOMP"] = "1"
            env["LD_LIBRARY_PATH"] = app.applicationInfo.nativeLibraryDir
            env["TMPDIR"] = tmp.path
            p = pb.start()
            process = p

            VmRuntime.qmpPath = null
            VmRuntime.vmId = -2
            VmRuntime.pid = pidOf(p)
            VmRuntime.state.value = VmState.Running(-2, VmRuntime.pid, sock.path)

            while (p.isAlive) delay(500)
            val code = p.exitValue()
            val tail = runCatching { log.readLines().takeLast(40).joinToString("\n") }.getOrDefault("")
            VmRuntime.state.value = VmState.Stopped(code, tail)
        } catch (t: Throwable) {
            VmRuntime.state.value = VmState.Failed(t.message ?: t.toString())
        } finally {
            try { p?.let { if (it.isAlive) it.destroyForcibly() } } catch (_: Exception) { }
            process = null
            VmRuntime.pid = 0
        }
    }
}
