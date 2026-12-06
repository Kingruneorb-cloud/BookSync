package com.booksync.app

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The app keeps itself up to date from the PC. The computer that runs BookSync hands out the
 * BookSync.apk lying in its folder (GET /api/app says which file it is, /api/app/apk is the
 * file). Whenever the book list is fetched, the phone asks; a file it has not seen is fetched,
 * and if it is this app in a newer version it is installed.
 *
 * Nothing comes from the internet, and Android itself refuses a file that was not signed with
 * the same key as the app that is installed.
 *
 * Installing ends the app, so it is done when the app is left and nothing is playing. From
 * Android 12 on an app may replace itself without a question, once the user has allowed it to
 * install apps ("Allow from this source", asked by Android at the first update). Until then,
 * and on older versions, the library shows "Update now" and Android's own questions follow the tap.
 */
object Updater {
    private const val TAG = "BookSync"
    private const val MAX_BYTES = 300L * 1024 * 1024

    /** The app's own screen is showing (Android's question can only be put then). */
    @Volatile var onScreen = false
    /** Sends an event to the page: "update" when the bar in the library should be drawn again, "toast" for a message. */
    @Volatile var tell: ((String, JSONObject) -> Unit)? = null
    @Volatile private var installingSince = 0L
    private val checking = AtomicBoolean(false)

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("booksync", Context.MODE_PRIVATE)
    private fun dir(ctx: Context) = File(ctx.filesDir, "update")
    private fun staged(ctx: Context) = File(dir(ctx), "BookSync.apk")
    private fun own(ctx: Context): PackageInfo = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
    private fun code(p: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= 28) p.longVersionCode else @Suppress("DEPRECATION") p.versionCode.toLong()
    private fun toast(text: String) { tell?.invoke("toast", JSONObject().put("text", text)) }

    fun version(ctx: Context): String = try { own(ctx).versionName ?: "" } catch (e: Exception) { "" }
    fun enabled(ctx: Context) = prefs(ctx).getBoolean("auto_update", true)
    fun setEnabled(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean("auto_update", on).apply()
        if (!on) { forget(ctx); tell?.invoke("update", JSONObject()) }
    }

    /** The user has switched on "Allow from this source" for this app. */
    private fun allowed(ctx: Context) = try { ctx.packageManager.canRequestPackageInstalls() } catch (e: Exception) { false }

    /** Android lets this app replace itself without asking (and has not said otherwise before). */
    private fun silent(ctx: Context) =
        Build.VERSION.SDK_INT >= 31 && allowed(ctx) && !prefs(ctx).getBoolean("update_ask", false)

    /** How the waiting update goes in: "auto" by itself, "first" after Android's one-time permission, "ask" with a question each time. */
    private fun how(ctx: Context) = when {
        silent(ctx) -> "auto"
        Build.VERSION.SDK_INT >= 31 && !allowed(ctx) -> "first"
        else -> "ask"
    }

    /** A newer app is waiting and can go in without a question. */
    fun quiet(ctx: Context) = enabled(ctx) && staged(ctx).exists() && silent(ctx)

    /** The newer app that has been fetched and waits to be installed, or null. */
    fun info(ctx: Context): JSONObject? {
        val p = prefs(ctx)
        if (!enabled(ctx) || !staged(ctx).exists() || p.getString("update_sha", "").isNullOrEmpty()) return null
        return JSONObject().put("version", p.getString("update_version", "") ?: "").put("how", how(ctx))
    }

    private fun forget(ctx: Context) {
        dir(ctx).listFiles()?.forEach { it.delete() }
        prefs(ctx).edit().remove("update_sha").remove("update_version").apply()
    }

    /** Never fetch this file again: it is not this app, not newer, or Android refused it. */
    private fun skip(ctx: Context, sha: String) {
        if (sha.isEmpty()) return
        val seen = prefs(ctx).getStringSet("update_skip", emptySet()).orEmpty().toList().takeLast(19) + sha
        prefs(ctx).edit().putStringSet("update_skip", seen.toSet()).apply()
    }

    private fun hex(md: MessageDigest) = md.digest().joinToString("") { "%02x".format(it) }

    /** This app's own file is told apart from the PC's by its checksum, worked out once per installed version. */
    private fun ownSha(ctx: Context): String {
        val p = prefs(ctx)
        val at = own(ctx).lastUpdateTime.toString()
        if (p.getString("own_sha_at", "") == at) return p.getString("own_sha", "") ?: ""
        val md = MessageDigest.getInstance("SHA-256")
        File(ctx.applicationInfo.sourceDir).inputStream().use { src ->
            val buf = ByteArray(1 shl 16)
            while (true) { val n = src.read(buf); if (n < 0) break; md.update(buf, 0, n) }
        }
        return hex(md).also { p.edit().putString("own_sha_at", at).putString("own_sha", it).apply() }
    }

    /** At start: an update that has gone in already (or a file that is no longer newer) is cleared away. */
    fun tidy(ctx: Context) {
        try {
            val f = staged(ctx)
            if (!f.exists()) { if (dir(ctx).exists()) forget(ctx); return }
            val pkg = ctx.packageManager.getPackageArchiveInfo(f.path, 0)
            if (pkg == null || pkg.packageName != ctx.packageName || code(pkg) <= code(own(ctx))) {
                forget(ctx)
                prefs(ctx).edit().remove("update_ask").apply() // the next one may try without a question again
            }
        } catch (e: Exception) { Log.w(TAG, "update: tidy failed", e) }
    }

    /**
     * Ask the PC which app it holds and fetch it if it is new to this phone. [open] is the
     * downloader's own connection (it adds the pairing code). Runs on a background thread.
     */
    fun check(ctx: Context, open: (String) -> HttpURLConnection) {
        if (!enabled(ctx) || !checking.compareAndSet(false, true)) return
        try {
            val info = try { JSONObject(open("/api/app").inputStream.bufferedReader().use { it.readText() }) }
                       catch (e: Exception) { return } // an older BookSync on the PC, or no BookSync.apk beside it
            val sha = info.optString("sha256").lowercase()
            val size = info.optLong("size")
            if (sha.length != 64 || size <= 0 || size > MAX_BYTES) return
            val p = prefs(ctx)
            val waiting = p.getString("update_sha", "") ?: ""
            if (sha == waiting && staged(ctx).exists()) return // fetched already; it waits to go in
            if (waiting.isNotEmpty()) { // the PC holds another file now: the one fetched earlier is no longer wanted
                forget(ctx)
                tell?.invoke("update", JSONObject())
            }
            if (sha in p.getStringSet("update_skip", emptySet()).orEmpty()) return
            if (sha == ownSha(ctx)) return // the PC holds the very app that is installed

            dir(ctx).mkdirs()
            val tmp = File(dir(ctx), "download.tmp")
            val md = MessageDigest.getInstance("SHA-256")
            var total = 0L
            open("/api/app/apk").inputStream.use { src ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(1 shl 16)
                    while (true) {
                        val n = src.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > size) break
                        md.update(buf, 0, n)
                        out.write(buf, 0, n)
                    }
                }
            }
            if (total != size || hex(md) != sha) { tmp.delete(); return } // it changed while it was being fetched: next time
            val pkg = ctx.packageManager.getPackageArchiveInfo(tmp.path, 0)
            if (pkg == null || pkg.packageName != ctx.packageName || code(pkg) <= code(own(ctx))) {
                Log.i(TAG, "update: the PC's app is not newer than this one (${pkg?.versionName})")
                tmp.delete()
                skip(ctx, sha)
                return
            }
            staged(ctx).delete()
            if (!tmp.renameTo(staged(ctx))) { tmp.delete(); return }
            p.edit().putString("update_sha", sha).putString("update_version", pkg.versionName ?: "").apply()
            Log.i(TAG, "update: fetched BookSync ${pkg.versionName} from the PC")
            tell?.invoke("update", JSONObject().put("fresh", true).put("version", pkg.versionName ?: "").put("how", how(ctx)))
        } catch (e: Exception) {
            Log.w(TAG, "update: check failed", e)
        } finally {
            checking.set(false)
        }
    }

    /** Hand the fetched app to Android. [byUser]: "Update now" was tapped, so say what went wrong. */
    @Synchronized fun install(ctx: Context, byUser: Boolean): Boolean {
        val f = staged(ctx)
        if (!enabled(ctx) || !f.exists()) return false
        val since = installingSince
        if (since != 0L && SystemClock.elapsedRealtime() - since < 120_000) return false // one is on its way
        return try {
            val installer = ctx.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            params.setAppPackageName(ctx.packageName)
            params.setSize(f.length())
            if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            val id = installer.createSession(params)
            installer.openSession(id).use { session ->
                session.openWrite("BookSync.apk", 0, f.length()).use { out ->
                    f.inputStream().use { it.copyTo(out) }
                    session.fsync(out)
                }
                val status = Intent(ctx, UpdateReceiver::class.java)
                    .putExtra("sha", prefs(ctx).getString("update_sha", "") ?: "")
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                session.commit(PendingIntent.getBroadcast(ctx, id, status, flags).intentSender)
            }
            installingSince = SystemClock.elapsedRealtime()
            Log.i(TAG, "update: handed to Android (session $id)")
            true
        } catch (e: Exception) {
            Log.w(TAG, "update: could not start the install", e)
            if (byUser) toast("The update could not be started: ${e.message ?: e}")
            false
        }
    }

    /** Android's answer to [install]. */
    internal fun onStatus(ctx: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: ""
        Log.i(TAG, "update: Android answered $status $message")
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm: Intent? =
                    if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                    else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_INTENT)
                if (onScreen && confirm != null) {
                    try { ctx.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); return } catch (e: Exception) { Log.w(TAG, "update: could not ask", e) }
                }
                // Android wants a tap and nobody is looking: offer "Update now" the next time the app is open
                try { ctx.packageManager.packageInstaller.abandonSession(intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)) } catch (e: Exception) { }
                prefs(ctx).edit().putBoolean("update_ask", true).apply()
                installingSince = 0
                tell?.invoke("update", JSONObject())
            }
            PackageInstaller.STATUS_SUCCESS -> {
                installingSince = 0
                prefs(ctx).edit().remove("update_ask").apply()
                forget(ctx)
            }
            PackageInstaller.STATUS_FAILURE_ABORTED -> installingSince = 0 // "Cancel" on Android's question: the update stays ready
            PackageInstaller.STATUS_FAILURE_STORAGE -> {
                installingSince = 0
                toast("There is not enough room on this phone to update BookSync.")
            }
            else -> {
                installingSince = 0
                skip(ctx, intent.getStringExtra("sha") ?: "")
                forget(ctx)
                toast("The newer BookSync from your PC could not be installed" + (if (message.isEmpty()) "." else ": $message"))
                tell?.invoke("update", JSONObject())
            }
        }
    }
}

/** Receives Android's answer about an update (see [Updater.install]). */
class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) = Updater.onStatus(ctx.applicationContext, intent)
}
