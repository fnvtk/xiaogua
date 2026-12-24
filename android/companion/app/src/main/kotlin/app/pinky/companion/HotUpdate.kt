package app.pinky.companion

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.util.Locale

/**
 * 热更新: a self-update channel independent from Pinky's GitHub releases,
 * so even a development build can roll itself forward. The feed address is
 * configurable in Settings ("小乖 → 自动更新 → 更新地址"); the feed uses the
 * same JSON shape as Pinky's feed or a flat {version, version_code, url,
 * sha256, size} object. Downloads are checked against the feed's sha256 and
 * size before Android installs, and install only succeeds when the same key
 * signed the APK, so a wrong feed can never push a foreign update.
 */
object HotUpdate {

    /** A newer build than this one. */
    data class Update(
        val version: String,
        val versionCode: Int,
        val url: String,
        val sha256: String,
        val size: Long,
        val notes: String,
    )

    enum class Failure { OFFLINE, MISMATCH, FAILED }

    class Mismatch(message: String) : Exception(message)

    private const val TAG = "PinkyHotUpdate"
    private const val PREFS = "hot_update"
    private const val MAX_FEED = 1 shl 20
    private const val MAX_SIZE = 200L shl 20
    private const val INTERVAL_MS = 6 * 60 * 60 * 1000L
    private const val ACTION = "app.pinky.companion.HOT_UPDATE_STATUS"

    @Volatile
    private var downloading = false

    /** Whether this build looks for updates: on whenever a feed is set. */
    fun enabled(context: Context): Boolean = feedUrl(context).isNotBlank()

    /** The feed URL the person configured, or the default. */
    fun feedUrl(context: Context): String =
        prefs(context).getString("feed", "").orEmpty().trim()

    fun setFeedUrl(context: Context, url: String) {
        prefs(context).edit().putString("feed", url.trim()).remove("checked").apply()
    }

    /** Whether a check is due: the last one is older than INTERVAL_MS. */
    fun due(context: Context): Boolean {
        if (!enabled(context)) return false
        val last = prefs(context).getLong("checked", 0)
        val now = System.currentTimeMillis()
        return now - last >= INTERVAL_MS || now < last
    }

    /**
     * Fetches the configured feed and returns the update it offers, or null
     * when this build is current. Runs on a background thread; throws when
     * the feed cannot be read or offers something invalid.
     */
    fun check(context: Context): Update? {
        if (!enabled(context)) return null
        val feedUrl = feedUrl(context)
        val feed = JSONObject(fetch(feedUrl))
        val u = parse(feed, Locale.getDefault())?.takeIf { it.versionCode > BuildConfig.VERSION_CODE }
        val e = prefs(context).edit().putLong("checked", System.currentTimeMillis())
        if (u != null) {
            e.putString("version", u.version).putInt("version_code", u.versionCode)
                .putString("url", u.url).putString("sha256", u.sha256).putLong("size", u.size)
                .putString("notes", u.notes)
        } else {
            e.remove("version").remove("version_code").remove("url").remove("sha256").remove("size").remove("notes")
        }
        e.apply()
        return u
    }

    /** The update the last check found, unless installed or put off. */
    fun offered(context: Context): Update? {
        if (!enabled(context)) return null
        val p = prefs(context)
        val version = p.getString("version", null) ?: return null
        val code = p.getInt("version_code", 0)
        val url = p.getString("url", null) ?: return null
        val sha256 = p.getString("sha256", null) ?: return null
        val size = p.getLong("size", 0)
        if (code <= BuildConfig.VERSION_CODE || p.getString("put_off", null) == version) return null
        if (!allowDownload(url) || !isSha256(sha256) || size !in 1..MAX_SIZE) return null
        return Update(version, code, url, sha256, size, p.getString("notes", null).orEmpty())
    }

    /** Stops offering this update; a later one is offered again. */
    fun putOff(context: Context, u: Update) {
        prefs(context).edit().putString("put_off", u.version).apply()
    }

    /**
     * Auto check on launch: when due and a newer build is offered, download
     * and ask Android to install it right away (a "hot update").
     */
    fun autoCheck(context: Context) {
        val app = context.applicationContext
        if (!enabled(app) || !due(app)) return
        CoreClient.background {
            val u = try {
                check(app)
            } catch (e: Exception) {
                Log.w(TAG, "auto update check failed", e)
                null
            } ?: return@background
            val main = Handler(Looper.getMainLooper())
            main.post {
                Toast.makeText(app, app.getString(R.string.xg_hot_update_found, u.version), Toast.LENGTH_LONG).show()
                startFrom(app, u)
            }
        }
    }

    /** Downloads and installs an update; done runs on a background thread. */
    fun start(context: Context, u: Update, done: (Failure?) -> Unit) {
        if (downloading) return
        downloading = true
        val app = context.applicationContext
        CoreClient.background {
            val f = try {
                install(app, u)
                null
            } catch (e: Mismatch) {
                Log.w(TAG, "the download does not match the feed: ${e.message}")
                Failure.MISMATCH
            } catch (e: Exception) {
                Log.w(TAG, "could not install the update", e)
                Failure.OFFLINE
            } finally {
                downloading = false
            }
            done(f)
        }
    }

    fun words(f: Failure): Int = when (f) {
        Failure.OFFLINE -> R.string.phone_update_download_offline
        Failure.MISMATCH -> R.string.phone_update_mismatch
        Failure.FAILED -> R.string.phone_update_install_failed
    }

    fun startFrom(context: Context, u: Update) {
        val app = context.applicationContext
        if (downloading) return
        Toast.makeText(app, R.string.phone_update_downloading, Toast.LENGTH_SHORT).show()
        val main = Handler(Looper.getMainLooper())
        start(app, u) { f ->
            if (f != null) main.post { Toast.makeText(app, words(f), Toast.LENGTH_LONG).show() }
        }
    }

    /**
     * The feed's update for this app: the Pinky-style
     * assets.android-arm64 shape or a flat {url, sha256, size}, both with a
     * sha256 and size the download is checked against.
     */
    fun parse(feed: JSONObject, locale: Locale): Update? {
        val version = feed.optString("version")
        val code = feed.optInt("version_code", 0)
        val a = feed.optJSONObject("assets")?.optJSONObject("android-arm64")
        val url = a?.optString("url") ?: feed.optString("url").takeIf { it.isNotEmpty() } ?: return null
        val sha256 = (a?.optString("sha256") ?: feed.optString("sha256")).lowercase(Locale.ROOT)
        val size = a?.optLong("size", 0) ?: feed.optLong("size", 0)
        if (version.isEmpty() || code <= 0 || !allowDownload(url) || !isSha256(sha256) || size !in 1..MAX_SIZE) return null
        val notes = if (locale.language == "zh") {
            feed.optJSONObject("localized_notes")?.optString("zh-Hans")?.takeIf { it.isNotEmpty() } ?: feed.optString("notes")
        } else {
            feed.optString("notes")
        }
        return Update(version, code, url, sha256, size, notes)
    }

    private fun install(context: Context, u: Update) {
        if (!allowDownload(u.url) || !isSha256(u.sha256) || u.size !in 1..MAX_SIZE) {
            throw Mismatch("the feed's asset is not acceptable")
        }
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(u.size)
        }
        val id = installer.createSession(params)
        val session = installer.openSession(id)
        var committed = false
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            download(u.url) { input ->
                session.openWrite("pinky.apk", 0, u.size).use { out ->
                    val buf = ByteArray(64 shl 10)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > u.size) throw Mismatch("longer than the feed's ${u.size} bytes")
                        digest.update(buf, 0, n)
                        out.write(buf, 0, n)
                    }
                    session.fsync(out)
                }
            }
            if (total != u.size) throw Mismatch("$total bytes, the feed says ${u.size}")
            val sum = hex(digest.digest())
            if (sum != u.sha256) throw Mismatch("sha256 $sum, the feed says ${u.sha256}")
            val intent = Intent(context, HotUpdateStatusReceiver::class.java).setAction(ACTION)
            val flags = android.app.PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) android.app.PendingIntent.FLAG_MUTABLE else 0)
            val pi = android.app.PendingIntent.getBroadcast(context, id, intent, flags)
            session.commit(pi.intentSender)
            committed = true
        } finally {
            if (!committed) session.abandon()
            session.close()
        }
    }

    private fun download(url: String, read: (java.io.InputStream) -> Unit) {
        var target = URL(url)
        repeat(5) {
            if (!allowDownload(target.toString())) throw Mismatch("not an allowed host: ${target.host}")
            val c = target.openConnection() as HttpURLConnection
            try {
                c.instanceFollowRedirects = false
                c.connectTimeout = 15_000
                c.readTimeout = 60_000
                c.setRequestProperty("User-Agent", UpdateCheck.userAgent)
                when (val code = c.responseCode) {
                    in 300..399 -> target = URL(target, c.getHeaderField("Location") ?: throw java.io.IOException("redirect without a location"))
                    200 -> {
                        c.inputStream.use(read)
                        return
                    }
                    else -> throw java.io.IOException("the update answered $code")
                }
            } finally {
                c.disconnect()
            }
        }
        throw java.io.IOException("too many redirects")
    }

    private fun fetch(url: String): String {
        var target = URL(url)
        repeat(5) {
            val c = target.openConnection() as HttpURLConnection
            try {
                c.instanceFollowRedirects = false
                c.connectTimeout = 15_000
                c.readTimeout = 15_000
                c.setRequestProperty("User-Agent", UpdateCheck.userAgent)
                c.setRequestProperty("Accept", "application/json")
                when (val code = c.responseCode) {
                    in 300..399 -> target = URL(target, c.getHeaderField("Location") ?: throw java.io.IOException("redirect without a location"))
                    200 -> {
                        val out = ByteArrayOutputStream()
                        c.inputStream.use { input ->
                            val buf = ByteArray(16 shl 10)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                if (out.size() > MAX_FEED) throw java.io.IOException("the feed is too large")
                            }
                        }
                        return out.toString("UTF-8")
                    }
                    else -> throw java.io.IOException("the feed answered $code")
                }
            } finally {
                c.disconnect()
            }
        }
        throw java.io.IOException("too many redirects")
    }

    /** https anywhere, or http on the phone itself (adb reverse test feeds). */
    private fun allowDownload(url: String): Boolean {
        val u = try {
            URI(url)
        } catch (_: Exception) {
            return false
        }
        if (u.rawUserInfo != null) return false
        return when (u.scheme?.lowercase()) {
            "https" -> u.port == -1 || u.port == 443
            "http" -> u.host?.lowercase() == "127.0.0.1" || u.host?.lowercase() == "localhost" || u.host?.lowercase() == "10.0.2.2"
            else -> false
        }
    }

    private fun isSha256(s: String): Boolean = s.length == 64 && s.all { it in '0'..'9' || it in 'a'..'f' }

    private fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

/** Hears how the hot update install went and shows Android's confirmation. */
class HotUpdateStatusReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                } ?: return
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                try {
                    context.startActivity(confirm)
                } catch (e: Exception) {
                    Log.w("PinkyHotUpdate", "could not ask to install the update", e)
                    Toast.makeText(context, R.string.phone_update_install_failed, Toast.LENGTH_LONG).show()
                }
            }
            PackageInstaller.STATUS_SUCCESS -> Unit
            PackageInstaller.STATUS_FAILURE_ABORTED -> Unit
            else -> {
                Log.w("PinkyHotUpdate", "the update was not installed: $status ${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}")
                Toast.makeText(context, R.string.phone_update_install_failed, Toast.LENGTH_LONG).show()
            }
        }
    }
}
