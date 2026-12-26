package dev.skitracker

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Online backup to benpewitt.com, signed in with a rhysfuller.com account.
 *
 * Sign-in: the browser opens benpewitt.com/auth/app/start with a PKCE challenge, the user signs
 * in at rhysfuller.com, and the site sends the browser back to dev.skitracker://auth with a
 * one-time code. The app swaps that code (plus its PKCE verifier) for its own API token.
 * The site's client secret never reaches the phone.
 */
object Cloud {
    const val BASE = "https://benpewitt.com"
    const val REDIRECT = "dev.skitracker://auth"
    private const val PREFS = "cloud"
    private val FILES = listOf(SessionStore.GPS, SessionStore.BARO, SessionStore.JUMPS, "pistes.json", SessionStore.RAW)

    data class Status(
        val signedIn: Boolean = false,
        val user: String? = null,
        val busy: Boolean = false,
        val message: String? = null,
        val lastSyncMs: Long = 0,
    )

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun refresh(ctx: Context) {
        val p = prefs(ctx)
        _status.value = _status.value.copy(
            signedIn = p.getString("token", null) != null,
            user = p.getString("user", null),
            lastSyncMs = p.getLong("last_sync", 0),
        )
    }

    private fun token(ctx: Context) = prefs(ctx).getString("token", null)

    // ---- sign-in -----------------------------------------------------------------------

    fun signIn(ctx: Context) {
        val rnd = SecureRandom()
        fun rand(n: Int) = ByteArray(n).also { rnd.nextBytes(it) }.let { b64(it) }
        val verifier = rand(48)
        val state = rand(16)
        prefs(ctx).edit().putString("verifier", verifier).putString("state", state).apply()
        val challenge = b64(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
        val url = "$BASE/auth/app/start?redirect_uri=" + enc(REDIRECT) +
            "&code_challenge=" + challenge + "&code_challenge_method=S256&state=" + enc(state)
        ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    fun isRedirect(uri: Uri?) = uri != null && uri.scheme == "dev.skitracker" && uri.host == "auth"

    /** Called with the dev.skitracker://auth redirect. Blocking: run off the main thread. */
    fun finishSignIn(ctx: Context, uri: Uri) {
        val p = prefs(ctx)
        val verifier = p.getString("verifier", null)
        val code = uri.getQueryParameter("code")
        if (verifier == null || code == null || uri.getQueryParameter("state") != p.getString("state", null)) {
            _status.value = _status.value.copy(message = "Sign-in link didn't match. Try again.")
            return
        }
        p.edit().remove("verifier").remove("state").apply()
        try {
            _status.value = _status.value.copy(busy = true, message = "Signing in…")
            val body = JSONObject().put("code", code).put("code_verifier", verifier).put("device", android.os.Build.MODEL)
            val res = JSONObject(request("POST", "/auth/app/token", null, body.toString().toByteArray(), "application/json"))
            val user = res.optJSONObject("user")
            val name = user?.optString("name")?.takeIf { it.isNotBlank() } ?: user?.optString("username") ?: "you"
            p.edit().putString("token", res.getString("token")).putString("user", name).apply()
            refresh(ctx)
            _status.value = _status.value.copy(busy = false, message = "Signed in as $name.")
            sync(ctx)
        } catch (e: Exception) {
            _status.value = _status.value.copy(busy = false, message = "Sign-in failed: ${e.message}")
        }
    }

    fun signOut(ctx: Context) {
        val tok = token(ctx)
        prefs(ctx).edit().remove("token").remove("user").apply()
        refresh(ctx)
        _status.value = _status.value.copy(message = "Signed out. Days stay on the phone and the server.")
        if (tok != null) Thread { runCatching { request("POST", "/auth/logout", tok, ByteArray(0), "application/json") } }.start()
    }

    // ---- sync --------------------------------------------------------------------------

    private val syncLock = Any()

    /**
     * Uploads days the server lacks (or whose files changed size) and downloads days the phone
     * lacks, so a reinstall or a new phone gets everything back. Blocking.
     */
    fun sync(ctx: Context) {
        val tok = token(ctx) ?: return
        synchronized(syncLock) {
            _status.value = _status.value.copy(busy = true, message = "Syncing…")
            try {
                val remote = HashMap<String, Map<String, Long>>()
                val days = JSONObject(request("GET", "/ski/api/days", tok)).getJSONArray("days")
                for (i in 0 until days.length()) {
                    val d = days.getJSONObject(i)
                    val files = d.getJSONObject("files")
                    remote[d.getString("id")] = files.keys().asSequence().associateWith { files.getLong(it) }
                }
                val live = TrackingState.state.value.let { if (it.recording) it.sessionId else null }
                val local = SessionStore.list(ctx).filter { it != live && !SessionStore.isDemo(ctx, it) }
                var up = 0
                var down = 0
                for (id in local) {
                    val dir = SessionStore.dir(ctx, id)
                    for (f in FILES) {
                        val file = File(dir, f)
                        if (!file.isFile || file.length() == 0L) continue
                        if (remote[id]?.get(f) == file.length()) continue
                        upload(tok, id, f, file)
                        up++
                    }
                }
                for ((id, files) in remote) {
                    if (id == live) continue
                    val dir = SessionStore.dir(ctx, id)
                    for ((f, size) in files) {
                        if (f !in FILES) continue
                        val file = File(dir, f)
                        if (file.isFile && file.length() == size) continue
                        if (file.isFile && id in local) continue // the phone's copy wins; it was just uploaded
                        dir.mkdirs()
                        download(tok, id, f, file)
                        down++
                    }
                    if (down > 0) SessionStore.invalidate(id)
                }
                val now = System.currentTimeMillis()
                prefs(ctx).edit().putLong("last_sync", now).apply()
                val msg = when {
                    up == 0 && down == 0 -> "Up to date."
                    else -> listOfNotNull(
                        if (up > 0) "uploaded $up file${if (up == 1) "" else "s"}" else null,
                        if (down > 0) "restored $down file${if (down == 1) "" else "s"}" else null,
                    ).joinToString(", ").replaceFirstChar { it.uppercase() } + "."
                }
                _status.value = _status.value.copy(busy = false, message = msg, lastSyncMs = now)
            } catch (e: AuthException) {
                prefs(ctx).edit().remove("token").apply()
                refresh(ctx)
                _status.value = _status.value.copy(busy = false, message = "Signed out by the server. Sign in again.")
            } catch (e: Exception) {
                _status.value = _status.value.copy(busy = false, message = "Sync failed: ${e.message}. It'll retry after the next recording.")
            }
        }
    }

    fun syncInBackground(ctx: Context) {
        val app = ctx.applicationContext
        if (token(app) == null) return
        Thread({ sync(app) }, "ski-sync").start()
    }

    // ---- http --------------------------------------------------------------------------

    private class AuthException : IOException("not signed in")

    private fun open(method: String, path: String, tok: String?): HttpURLConnection =
        (URL(BASE + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 15_000
            readTimeout = 60_000
            setRequestProperty("User-Agent", "Frostbyte/" + BuildInfo.VERSION)
            if (tok != null) setRequestProperty("Authorization", "Bearer $tok")
        }

    private fun check(c: HttpURLConnection) {
        val code = c.responseCode
        if (code == 401) throw AuthException()
        if (code !in 200..299) {
            val msg = runCatching { JSONObject(c.errorStream.bufferedReader().readText()).optString("error") }.getOrNull()
            throw IOException(msg?.takeIf { it.isNotBlank() } ?: "server answered $code")
        }
    }

    private fun request(method: String, path: String, tok: String?, body: ByteArray? = null, type: String? = null): String {
        val c = open(method, path, tok)
        try {
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", type ?: "application/octet-stream")
                c.setFixedLengthStreamingMode(body.size)
                c.outputStream.use { it.write(body) }
            }
            check(c)
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }

    private fun upload(tok: String, id: String, name: String, file: File) {
        val c = open("PUT", "/ski/api/days/$id/$name", tok)
        try {
            c.doOutput = true
            c.readTimeout = 300_000
            c.setRequestProperty("Content-Type", "application/octet-stream")
            c.setFixedLengthStreamingMode(file.length())
            file.inputStream().use { input -> c.outputStream.use { input.copyTo(it, 64 * 1024) } }
            check(c)
            c.inputStream.close()
        } finally {
            c.disconnect()
        }
    }

    private fun download(tok: String, id: String, name: String, file: File) {
        val c = open("GET", "/ski/api/days/$id/$name", tok)
        try {
            c.readTimeout = 300_000
            check(c)
            val tmp = File(file.path + ".part")
            c.inputStream.use { input -> tmp.outputStream().use { input.copyTo(it, 64 * 1024) } }
            if (!tmp.renameTo(file)) throw IOException("couldn't save $name")
        } finally {
            c.disconnect()
        }
    }

    private fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
}

object BuildInfo {
    var VERSION = "?"

    @Volatile private var code = 0L
    /** The app's version code. */
    fun code(ctx: Context): Long {
        if (code == 0L) code = runCatching { androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(ctx.packageManager.getPackageInfo(ctx.packageName, 0)) }.getOrDefault(0L)
        return code
    }
}
