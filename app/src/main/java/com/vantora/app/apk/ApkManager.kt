package com.vantora.app.apk

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.net.Uri.fromParts
import android.os.Build
import android.provider.Settings
import androidx.core.content.pm.PackageInfoCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.util.zip.ZipInputStream

data class ApkInfo(
    val packageName: String, val label: String, val versionName: String?, val versionCode: Long,
    val minSdk: Int, val targetSdk: Int, val permissions: List<String>, val icon: Bitmap?,
    val installed: Boolean, val installedVersion: String?, val bundleParts: Int = 1
)

data class InstalledApp(val pkg: String, val label: String, val system: Boolean)

/** Pure helpers for .apks / .xapk / .apkm bundles (a zip that holds a base APK plus split APKs). */
object ApkBundle {
    private val abiTokens = listOf("arm64_v8a", "armeabi_v7a", "x86_64", "x86", "mips64", "mips")

    fun leaf(entryName: String): String = entryName.substringAfterLast('/').lowercase()

    private fun normalize(s: String) = s.lowercase().replace('-', '_')

    /** True when this entry is a CPU-architecture split for an ABI the device cannot run. */
    fun isForeignAbi(entryName: String, deviceAbis: List<String>): Boolean {
        val n = normalize(leaf(entryName))
        val mine = deviceAbis.map { normalize(it) }.toSet()
        // longest names first so "x86_64" is not mistaken for "x86"
        val token = abiTokens.sortedByDescending { it.length }.firstOrNull { n.contains(it) } ?: return false
        return token !in mine
    }

    /** Which APK entries of the bundle should be installed together. */
    fun installable(names: List<String>, deviceAbis: List<String>): List<String> {
        val apks = names.filter { it.lowercase().endsWith(".apk") }
        val hasSplits = apks.any { it.lowercase().startsWith("splits/") }
        val usable = apks.filter { !isForeignAbi(it, deviceAbis) }
        if (hasSplits) return usable.filter { !it.lowercase().startsWith("standalones/") }
        if (usable.any { it.lowercase().startsWith("standalones/") }) return listOfNotNull(usable.firstOrNull())
        return usable
    }

    /** The entry that holds the app's manifest, icon and name (used only to show information). */
    fun pickBase(names: List<String>): String? {
        val apks = names.filter { it.lowercase().endsWith(".apk") }
        apks.firstOrNull { leaf(it) == "base.apk" }?.let { return it }
        apks.firstOrNull { leaf(it).startsWith("base-master") }?.let { return it }
        return apks.firstOrNull {
            val l = leaf(it)
            !l.startsWith("config.") && !l.startsWith("split_config") && !l.startsWith("base-") && !l.contains("config")
        } ?: apks.firstOrNull()
    }
}

/**
 * Android APKs are installed by Android itself (PackageInstaller) and run as ordinary Android apps on the
 * tablet's real processor and graphics chip. This has nothing to do with the Windows VM or Wine.
 * Supports plain .apk and split bundles (.apks / .xapk / .apkm). OBB data files inside bundles are not copied.
 */
class ApkManager(private val ctx: Context) {
    companion object {
        const val ACTION = "com.vantora.app.APK_INSTALL_RESULT"
        val events = MutableSharedFlow<String>(extraBufferCapacity = 16)
    }

    private val pm get() = ctx.packageManager

    private fun stream(uri: Uri): InputStream = ctx.contentResolver.openInputStream(uri) ?: error("Cannot open the file")

    /** Entry names if the file is a bundle; null if it is a plain APK. */
    private fun bundleEntries(uri: Uri): List<String>? {
        val names = mutableListOf<String>()
        ZipInputStream(stream(uri)).use { z ->
            var e = z.nextEntry
            while (e != null) {
                if (e.name == "AndroidManifest.xml") return null
                names += e.name
                e = z.nextEntry
            }
        }
        return if (names.any { it.lowercase().endsWith(".apk") }) names else null
    }

    suspend fun inspect(uri: Uri): ApkInfo? = withContext(Dispatchers.IO) {
        val tmp = File(ctx.cacheDir, "inspect-${uri.hashCode()}.apk")
        try {
            val entries = bundleEntries(uri)
            var parts = 1
            if (entries == null) {
                stream(uri).use { i -> tmp.outputStream().use { o -> i.copyTo(o) } }
            } else {
                val base = ApkBundle.pickBase(entries) ?: return@withContext null
                parts = ApkBundle.installable(entries, Build.SUPPORTED_ABIS.toList()).size
                ZipInputStream(stream(uri)).use { z ->
                    var e = z.nextEntry
                    while (e != null) {
                        if (e.name == base) { tmp.outputStream().use { o -> z.copyTo(o) }; break }
                        e = z.nextEntry
                    }
                }
            }
            @Suppress("DEPRECATION")
            val pi = pm.getPackageArchiveInfo(tmp.path, PackageManager.GET_PERMISSIONS) ?: return@withContext null
            val ai = pi.applicationInfo ?: return@withContext null
            ai.sourceDir = tmp.path; ai.publicSourceDir = tmp.path
            val label = ai.loadLabel(pm).toString()
            val icon = try { ai.loadIcon(pm).toBitmap(96, 96) } catch (t: Throwable) { null }
            @Suppress("DEPRECATION")
            val inst = try { pm.getPackageInfo(pi.packageName, 0) } catch (e: PackageManager.NameNotFoundException) { null }
            ApkInfo(pi.packageName, label, pi.versionName, PackageInfoCompat.getLongVersionCode(pi),
                ai.minSdkVersion, ai.targetSdkVersion, pi.requestedPermissions?.toList() ?: emptyList(), icon,
                inst != null, inst?.versionName, parts)
        } catch (t: Throwable) { null } finally { tmp.delete() }
    }

    fun isInstalled(pkg: String) = try { @Suppress("DEPRECATION") pm.getPackageInfo(pkg, 0); true } catch (e: PackageManager.NameNotFoundException) { false }

    /** Installs through Android's official PackageInstaller (single APK or all parts of a bundle in one session). */
    suspend fun install(uri: Uri) = withContext(Dispatchers.IO) {
        val entries = bundleEntries(uri)
        val installer = pm.packageInstaller
        val id = installer.createSession(PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL))
        try {
            installer.openSession(id).use { s ->
                if (entries == null) {
                    stream(uri).use { inp -> s.openWrite("base.apk", 0, -1).use { out -> inp.copyTo(out); s.fsync(out) } }
                } else {
                    val chosen = ApkBundle.installable(entries, Build.SUPPORTED_ABIS.toList()).toSet()
                    require(chosen.isNotEmpty()) { "No APK files found inside this bundle" }
                    var n = 0
                    ZipInputStream(stream(uri)).use { z ->
                        var e = z.nextEntry
                        while (e != null) {
                            if (!e.isDirectory && e.name in chosen) {
                                s.openWrite("part_${n++}.apk", 0, -1).use { out -> z.copyTo(out); s.fsync(out) }
                            }
                            e = z.nextEntry
                        }
                    }
                }
                val intent = Intent(ctx, InstallResultReceiver::class.java).setAction(ACTION)
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                s.commit(PendingIntent.getBroadcast(ctx, id, intent, flags).intentSender)
            }
        } catch (t: Throwable) {
            try { installer.abandonSession(id) } catch (_: Exception) { }
            throw t
        }
    }

    fun launch(pkg: String): Boolean {
        val i = pm.getLaunchIntentForPackage(pkg) ?: return false
        ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); return true
    }

    /** Opens the app's page in Google Play (falls back to the web page). */
    fun openStore(pkg: String) {
        val market = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$pkg")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try { ctx.startActivity(market) } catch (e: Exception) {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=$pkg")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    fun openAppSettings(pkg: String) {
        ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, fromParts("package", pkg, null)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    fun uninstall(pkg: String) {
        ctx.startActivity(Intent(Intent.ACTION_DELETE, fromParts("package", pkg, null)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    fun installedLaunchable(): List<InstalledApp> {
        val q = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        @Suppress("DEPRECATION")
        return pm.queryIntentActivities(q, 0)
            .map { InstalledApp(it.activityInfo.packageName, it.loadLabel(pm).toString(), (it.activityInfo.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0) }
            .distinctBy { it.pkg }.sortedBy { it.label.lowercase() }
    }

    fun icon(pkg: String): Bitmap? = try { pm.getApplicationIcon(pkg).toBitmap(96, 96) } catch (t: Throwable) { null }

    fun pinShortcut(pkg: String, label: String): Boolean {
        val launch = pm.getLaunchIntentForPackage(pkg) ?: return false
        if (!ShortcutManagerCompat.isRequestPinShortcutSupported(ctx)) return false
        val bmp = icon(pkg) ?: return false
        val info = ShortcutInfoCompat.Builder(ctx, "app-$pkg").setShortLabel(label).setIcon(IconCompat.createWithBitmap(bmp)).setIntent(launch).build()
        return ShortcutManagerCompat.requestPinShortcut(ctx, info, null)
    }
}

class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        when (val st = i.getIntExtra(PackageInstaller.EXTRA_STATUS, -1)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm: Intent? = if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java) else i.getParcelableExtra(Intent.EXTRA_INTENT)
                confirm?.let { c.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }
            PackageInstaller.STATUS_SUCCESS -> ApkManager.events.tryEmit("Installed successfully.")
            else -> ApkManager.events.tryEmit("Install did not complete ($st): ${i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "unknown reason"}")
        }
    }
}
