package com.jum3a.livetranslate.diag

import android.content.Context
import android.content.Intent
import android.util.Base64
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * Session and crash reports. They are saved on the phone first, then uploaded under diagnostics/ in
 * a GitHub repository with the user's own token (entered in Settings), where they can be read on the
 * PC. The repository may be public, so reports are readable by anyone there. Each upload's commit
 * message carries [skip ci], so it starts no release or test run. Without a token they can still be
 * shared from the phone.
 */
class Reports(
    private val app: Context,
    http: OkHttpClient,
    private val diag: Diagnostics,
    private val token: () -> String,
    val repo: String,
) {
    sealed interface Status {
        data object Idle : Status
        data object Sending : Status
        data class Sent(val count: Int, val at: Long) : Status
        data class Failed(val message: String) : Status
    }

    private val http = http.newBuilder().build()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val _status = MutableStateFlow<Status>(Status.Idle)
    val status: StateFlow<Status> = _status.asStateFlow()

    /** The repository was checked to be writable with the current token. */
    @Volatile private var checkedToken: String? = null

    fun pending(): List<File> = diag.pendingDir.listFiles()?.filter { it.isFile && it.name.endsWith(".md") }?.sortedBy { it.name }.orEmpty()

    fun pendingCrashes(): List<File> = pending().filter { it.name.endsWith("_crash.md") }

    /** Saves a report and, if a token is set and [send] is true, uploads everything waiting. */
    fun save(kind: String, text: String, send: Boolean): File {
        val f = File(diag.pendingDir, "${Diagnostics.FILE_TIME.format(java.util.Date())}_$kind.md")
        f.writeText(text)
        diag.log("report", "saved ${f.name} (${text.length} chars)")
        if (send) sendPending()
        return f
    }

    fun sendPending() {
        if (token().isBlank()) return
        scope.launch { upload() }
    }

    suspend fun upload(): Boolean = mutex.withLock {
        val files = pending()
        if (files.isEmpty() || token().isBlank()) return@withLock true
        _status.value = Status.Sending
        var sent = 0
        try {
            ensureRepo(token())
            for (f in files) {
                put(token(), "$DIR/${f.name.take(7)}/${f.name}", f.readText(), "Alo report ${f.nameWithoutExtension} [skip ci]")
                File(app.filesDir, "diag/sent").apply { mkdirs() }.let { dir ->
                    f.copyTo(File(dir, f.name), overwrite = true)
                    dir.listFiles()?.sortedBy { it.name }?.dropLast(KEEP_SENT)?.forEach { it.delete() }
                }
                f.delete()
                sent++
            }
            diag.log("report", "uploaded $sent to $repo")
            _status.value = Status.Sent(sent, System.currentTimeMillis())
            true
        } catch (e: Exception) {
            diag.log("report", "upload failed: ${e.message}")
            _status.value = Status.Failed(e.message ?: "Upload failed")
            false
        }
    }

    /** For the Test button: the token can write to the repository. */
    suspend fun test(token: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        checkedToken = null
        ensureRepo(token)
        true to "Works · $repo"
    }

    /** Moves a waiting report out of the queue (it was shared by hand, or dismissed); returns where it went. */
    fun archive(file: File): File {
        val dir = File(app.filesDir, "diag/sent").apply { mkdirs() }
        val target = File(dir, file.name)
        if (file.parentFile != dir) {
            file.copyTo(target, overwrite = true)
            file.delete()
        }
        dir.listFiles()?.sortedBy { it.name }?.dropLast(KEEP_SENT)?.forEach { it.delete() }
        return target
    }

    /** A share sheet for a report, for sending it without GitHub. */
    fun shareIntent(file: File): Intent {
        val uri = FileProvider.getUriForFile(app, "${app.packageName}.files", file)
        return Intent.createChooser(
            Intent(Intent.ACTION_SEND).setType("text/markdown")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .putExtra(Intent.EXTRA_SUBJECT, file.name)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
            "Share report",
        )
    }

    private fun ensureRepo(token: String) {
        if (checkedToken == token) return
        val json = call(Request.Builder().url("$API/repos/$repo").github(token).get().build())
        val push = json.optJSONObject("permissions")?.optBoolean("push", false) ?: false
        if (!push) throw IOException(noWrite)
        // A public repository answers the read above even for a token without access to it, and
        // "push" shows the owner's rights, not the token's. Writing a tiny blob proves the token can
        // write; it adds no commit, starts nothing, and the same text is stored only once.
        val blob = JSONObject().put("content", "Alo token check").put("encoding", "utf-8")
        call(
            Request.Builder().url("$API/repos/$repo/git/blobs").github(token)
                .post(blob.toString().toRequestBody("application/json".toMediaType())).build(),
            denied = noWrite,
        )
        checkedToken = token
    }

    private fun put(token: String, path: String, content: String, message: String) {
        val body = JSONObject()
            .put("message", message)
            .put("content", Base64.encodeToString(content.toByteArray(), Base64.NO_WRAP))
        call(
            Request.Builder().url("$API/repos/$repo/contents/$path").github(token)
                .put(body.toString().toRequestBody("application/json".toMediaType())).build(),
            denied = noWrite,
        )
    }

    /** GitHub answers 403 or 404 to a write the token isn't allowed; say what to change on the token. */
    private val noWrite get() =
        "Token can't write to $repo. On GitHub, give it Only select repositories: ${repo.substringAfter('/')}, " +
            "and Contents: Read and write."

    private fun call(request: Request, denied: String? = null): JSONObject {
        http.newCall(request).execute().use { resp ->
            val text = resp.body.string()
            if (!resp.isSuccessful) {
                val msg = runCatching { JSONObject(text).optString("message") }.getOrNull()?.ifBlank { null }
                throw IOException(
                    when (resp.code) {
                        401 -> "Token rejected"
                        403 -> denied ?: "Token can't write to $repo"
                        404 -> denied ?: "No access to $repo"
                        422 -> "GitHub refused the file${msg?.let { ": $it" } ?: ""}"
                        else -> "GitHub: ${msg ?: "HTTP ${resp.code}"}"
                    },
                )
            }
            return runCatching { JSONObject(text) }.getOrDefault(JSONObject())
        }
    }

    private fun Request.Builder.github(token: String) = apply {
        header("Authorization", "Bearer $token")
        header("Accept", "application/vnd.github+json")
        header("X-GitHub-Api-Version", "2022-11-28")
    }

    companion object {
        private const val API = "https://api.github.com"
        private const val KEEP_SENT = 30
        /** Folder in the repository; release.yml and tests.yml ignore pushes that touch only it. */
        private const val DIR = "diagnostics/reports"

        /** GitHub's form for a fine-grained token, filled in: write access to repository contents, no expiry. */
        fun tokenUrl(repo: String): String {
            val owner = repo.substringBefore('/')
            return "https://github.com/settings/personal-access-tokens/new" +
                "?name=Alo+reports&description=Upload+Alo+reports+to+${repo.replace("/", "%2F")}" +
                "&target_name=$owner&expires_in=none&contents=write"
        }
    }
}
