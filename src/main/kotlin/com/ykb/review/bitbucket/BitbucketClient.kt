package com.ykb.review.bitbucket

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.ykb.review.config.ConfigValidation
import com.ykb.review.config.ConfigurationError
import com.ykb.review.config.ReviewSettingsState
import com.ykb.review.config.SecretStore
import com.ykb.review.net.Http
import com.ykb.review.util.Cancellation
import com.ykb.review.util.arr
import com.ykb.review.util.bool
import com.ykb.review.util.long
import com.ykb.review.util.obj
import com.ykb.review.util.str
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * Bitbucket Server / Data Center REST istemcisi (VS Code client.ts BitbucketServerClient karşılığı).
 */
class BitbucketClient(
    baseUrl: String,
    private val token: String,
    private val http: OkHttpClient = Http.client(30, 60, 30, false),
) {
    val webBaseUrl: String
    private val apiBaseUrl: String
    private val allowedOrigin: String

    init {
        if (token.isBlank()) throw ConfigurationError("Bitbucket kimlik bilgisi ayarlanmamış.")
        val base = ConfigValidation.bitbucketBaseUrl(baseUrl)
        webBaseUrl = base.replace(API_SUFFIX, "")
        apiBaseUrl = if (API_SUFFIX.containsMatchIn(base)) base else "$base/rest/api/1.0"
        allowedOrigin = Http.origin(apiBaseUrl)
    }

    /** Kimlik bilgisini doğrular (ayarlar ekranındaki bağlantı testi). Erişilebilen PR sayısı (ilk sayfa) döner. */
    fun verifyAccess(): Int {
        val page = JsonParser.parseString(send("$apiBaseUrl/dashboard/pull-requests?role=REVIEWER&state=OPEN&limit=25")).obj()
        return page.get("values").arr().size()
    }

    fun listRepositories(): List<BitbucketRepository> {
        val result = mutableListOf<BitbucketRepository>()
        paginate("$apiBaseUrl/repos?limit=100") { item ->
            val slug = item.str("slug")
            if (slug.isNotEmpty()) {
                result.add(
                    BitbucketRepository(
                        baseUrl = webBaseUrl,
                        projectKey = item.get("project").obj().str("key"),
                        slug = slug,
                        name = item.str("name").ifEmpty { slug },
                    )
                )
            }
            false
        }
        return result
    }

    /** Kullanıcının REVIEWER olduğu tüm açık PR'lar (dashboard API'si, proje/repo bilgisi gerekmez). */
    /** Reviewer olunan açık PR'lar; [includeAuthored] ise kullanıcının kendi açtıkları da (tekrarsız). */
    fun listOpenPullRequestsForReviewer(includeAuthored: Boolean = false): List<PullRequest> {
        val result = LinkedHashMap<String, PullRequest>()
        val roles = if (includeAuthored) listOf("REVIEWER", "AUTHOR") else listOf("REVIEWER")
        for (role in roles) {
            paginate("$apiBaseUrl/dashboard/pull-requests?role=$role&state=OPEN&limit=100") { item ->
                val pr = toPullRequest(item)
                result.putIfAbsent("${pr.ref.projectKey}/${pr.ref.repositorySlug}/${pr.ref.pullRequestId}", pr)
                false
            }
        }
        return result.values.toList()
    }

    fun getPullRequest(ref: PullRequestRef): PullRequest =
        toPullRequest(JsonParser.parseString(send(pullRequestUrl(ref))).obj())

    /** Ham unified diff (`.diff` uç noktası; `/diff` JSON döndürdüğü için kullanılmaz). */
    fun getPullRequestDiff(ref: PullRequestRef): String {
        val text = send("${pullRequestUrl(ref)}.diff", accept = "text/plain")
        if (!text.contains("diff --git") && text.trimStart().startsWith("{")) {
            throw IllegalStateException("Bitbucket ham diff yerine JSON döndürdü; Bitbucket sürümü .diff uç noktasını desteklemiyor olabilir.")
        }
        return text
    }

    fun getLatestCommitHash(ref: PullRequestRef): String =
        JsonParser.parseString(send(pullRequestUrl(ref))).obj().get("fromRef").obj().str("latestCommit")

    /** PR'da değişen dosyalar ve karşılaştırma commit'leri (yerel diff görüntüleyici için). */
    fun getPullRequestChanges(ref: PullRequestRef, maxFiles: Int = MAX_CHANGED_FILES): PullRequestChanges {
        val pr = JsonParser.parseString(send(pullRequestUrl(ref))).obj()
        val fromRef = pr.get("fromRef").obj()
        val sourceRepo = fromRef.get("repository").obj()
        var fromHash = fromRef.str("latestCommit")
        var toHash = ""
        val files = mutableListOf<PullRequestFileChange>()
        var truncated = false
        var start = 0L
        while (true) {
            val page = JsonParser.parseString(send("${pullRequestUrl(ref)}/changes?limit=500&start=$start")).obj()
            if (page.str("fromHash").isNotEmpty()) fromHash = page.str("fromHash")
            if (page.str("toHash").isNotEmpty()) toHash = page.str("toHash")
            for (value in page.get("values").arr()) {
                val item = value.obj()
                val nodeType = item.str("nodeType")
                if (nodeType.isNotEmpty() && !nodeType.equals("FILE", ignoreCase = true)) continue
                val path = item.get("path").obj().str("toString")
                if (path.isEmpty()) continue
                if (files.size >= maxFiles) {
                    truncated = true
                    break
                }
                files.add(
                    PullRequestFileChange(
                        path = path,
                        srcPath = item.get("srcPath").obj().str("toString").ifEmpty { null },
                        type = item.str("type").uppercase().ifEmpty { "MODIFY" },
                    )
                )
            }
            if (truncated || page.bool("isLastPage")) break
            val next = page.long("nextPageStart") ?: break
            if (next <= start) break
            start = next
        }
        if (toHash.isEmpty()) toHash = pr.get("toRef").obj().str("latestCommit")
        return PullRequestChanges(
            fromHash = fromHash,
            toHash = toHash,
            sourceProjectKey = sourceRepo.get("project").obj().str("key").ifEmpty { ref.projectKey },
            sourceRepositorySlug = sourceRepo.str("slug").ifEmpty { ref.repositorySlug },
            files = files,
            truncated = truncated,
        )
    }

    /**
     * Dosyanın belirli commit'teki ham içeriği. Dosya o commit'te yoksa null.
     * @throws FileTooLargeException içerik [maxBytes] sınırını aşarsa
     */
    /** [commit] boşsa reponun varsayılan dalı okunur (Bitbucket `at` verilmezse varsayılan dalı sunar). */
    fun getRawFile(projectKey: String, repositorySlug: String, path: String, commit: String, maxBytes: Int = MAX_RAW_BYTES): ByteArray? {
        val encodedPath = path.split('/').filter { it.isNotEmpty() }.joinToString("/") { encode(it) }
        val at = commit.trim().takeIf { it.isNotEmpty() }?.let { "?at=${encode(it)}" }.orEmpty()
        val url = "$apiBaseUrl/projects/${encode(projectKey)}/repos/${encode(repositorySlug)}/raw/$encodedPath$at"
        return try {
            exchange(url, "*/*", null) { response ->
                val stream = response.body?.byteStream() ?: return@exchange ByteArray(0)
                val bytes = stream.readNBytes(maxBytes + 1)
                if (bytes.size > maxBytes) throw FileTooLargeException(path, maxBytes)
                bytes
            }
        } catch (e: BitbucketHttpException) {
            if (e.status == 404) null else throw e
        }
    }

    /**
     * PR'daki tüm yorumları (yanıtlar dahil) gezer. Server'ın GET /comments uç noktası dosya yolu istediği için
     * PR geneli yorumlar /activities üzerinden okunur.
     */
    fun hasComment(ref: PullRequestRef, predicate: (String) -> Boolean): Boolean {
        val seen = HashSet<Long>()
        fun visitThread(comment: JsonObject): Boolean {
            val id = comment.long("id") ?: 0L
            if (seen.add(id) && !comment.bool("deleted") && predicate(comment.str("text"))) return true
            return comment.get("comments").arr().any { visitThread(it.obj()) }
        }
        return paginate("${pullRequestUrl(ref)}/activities?limit=100") { activity ->
            val comment = activity.get("comment").obj()
            comment.size() > 0 && visitThread(comment)
        }
    }

    /** PR'daki tüm yorumlar (yanıtlar dahil); silinmişler de döner. */
    fun listComments(ref: PullRequestRef): List<PullRequestComment> {
        val result = LinkedHashMap<Long, PullRequestComment>()
        fun visitThread(comment: JsonObject) {
            val parsed = toComment(comment)
            if (!result.containsKey(parsed.id)) result[parsed.id] = parsed
            comment.get("comments").arr().forEach { visitThread(it.obj()) }
        }
        paginate("${pullRequestUrl(ref)}/activities?limit=100") { activity ->
            val comment = activity.get("comment").obj()
            if (comment.size() > 0) visitThread(comment)
            false
        }
        return result.values.toList()
    }

    fun addGeneralComment(ref: PullRequestRef, text: String): PullRequestComment {
        require(text.isNotBlank()) { "Yorum metni boş olamaz." }
        val body = JsonObject().apply { addProperty("text", text) }
        return toComment(JsonParser.parseString(send("${pullRequestUrl(ref)}/comments", jsonBody = body.toString())).obj())
    }

    /** Eklentinin attığı bir yorumu siler (aynı commit için bir ekip arkadaşının incelemesi önce yayımlandığında). */
    fun deleteComment(ref: PullRequestRef, comment: PullRequestComment) {
        send("${pullRequestUrl(ref)}/comments/${comment.id}?version=${comment.version}", method = "DELETE")
    }

    /**
     * İki commit arasındaki JSON diff (`since` → `until`), bağlam satırları olmadan. Önceki AI incelemesinden bu yana
     * değişenleri bulmak için kullanılır; commit artık yoksa (ör. force push) [BitbucketHttpException] fırlatır.
     */
    fun getCommitRangeDiff(projectKey: String, repositorySlug: String, since: String, until: String): JsonObject =
        JsonParser.parseString(
            send("$apiBaseUrl/projects/${encode(projectKey)}/repos/${encode(repositorySlug)}/commits/${encode(until)}/diff?since=${encode(since)}&contextLines=0&withComments=false"),
        ).obj()

    /** Bitbucket arayüzünün satır yorumlarında kullandığı etkin diff commit'leri; alınamazsa null. */
    fun getEffectiveDiffHashes(ref: PullRequestRef): DiffHashes? {
        val page = JsonParser.parseString(send("${pullRequestUrl(ref)}/changes?limit=1")).obj()
        val fromHash = page.str("fromHash")
        val toHash = page.str("toHash")
        return if (fromHash.isNotEmpty() && toHash.isNotEmpty()) DiffHashes(fromHash, toHash) else null
    }

    fun addInlineComment(ref: PullRequestRef, text: String, location: InlineCommentLocation, hashes: DiffHashes? = null): PullRequestComment {
        require(text.isNotBlank()) { "Yorum metni boş olamaz." }
        val anchor = JsonObject().apply {
            addProperty("diffType", "EFFECTIVE")
            // Hash'ler olmadan Bitbucket satırı diff'te bulamayıp yorumu dosya başına iliştirebiliyor.
            if (hashes != null) {
                addProperty("fromHash", hashes.fromHash)
                addProperty("toHash", hashes.toHash)
            }
            addProperty("path", location.path)
            // srcPath yalnızca yeniden adlandırmada gönderilir; yeni dosyada var olmayan kaynak yolu anchor'ı bozar.
            if (location.srcPath != null) addProperty("srcPath", location.srcPath)
            addProperty("line", location.line)
            addProperty("lineType", location.lineType)
            addProperty("fileType", if (location.side == "old") "FROM" else "TO")
        }
        val body = JsonObject().apply {
            addProperty("text", text)
            add("anchor", anchor)
        }
        return toComment(JsonParser.parseString(send("${pullRequestUrl(ref)}/comments", jsonBody = body.toString())).obj())
    }

    // ---------------------------------------------------------------- internals

    private fun toComment(item: JsonObject): PullRequestComment = PullRequestComment(
        id = item.long("id") ?: 0L,
        text = item.str("text"),
        deleted = item.bool("deleted"),
        version = (item.long("version") ?: 0L).toInt(),
    )

    private fun pullRequestUrl(ref: PullRequestRef): String =
        "$apiBaseUrl/projects/${encode(ref.projectKey)}/repos/${encode(ref.repositorySlug)}/pull-requests/${ref.pullRequestId}"

    /** Sayfalı uç noktayı gezer; visitor true dönerse durur ve true döner. */
    private fun paginate(firstUrl: String, visitor: (JsonObject) -> Boolean): Boolean {
        var start = 0L
        val separator = if (firstUrl.contains('?')) "&" else "?"
        while (true) {
            val page = JsonParser.parseString(send("$firstUrl${separator}start=$start")).obj()
            for (value in page.get("values").arr()) {
                if (visitor(value.obj())) return true
            }
            if (page.bool("isLastPage")) return false
            val next = page.long("nextPageStart") ?: return false
            if (next <= start) return false
            start = next
        }
    }

    private fun send(url: String, accept: String = "application/json", jsonBody: String? = null, method: String? = null): String =
        exchange(url, accept, jsonBody, method) { it.body?.string().orEmpty() }

    private fun <T> exchange(url: String, accept: String, jsonBody: String?, method: String? = null, read: (Response) -> T): T {
        if (Http.origin(url) != allowedOrigin) {
            throw IllegalStateException("Bitbucket kimlik bilgisi beklenmeyen bir adrese gönderilmeyecek.")
        }
        var attempt = 0
        while (true) {
            Cancellation.check()
            val builder = Request.Builder()
                .url(url)
                .header("Accept", accept)
                .header("Authorization", "Bearer $token")
                .header("X-Atlassian-Token", "no-check")
            when {
                method == "DELETE" -> builder.delete()
                jsonBody != null -> builder.post(jsonBody.toRequestBody(Http.JSON))
                else -> builder.get()
            }

            val response = Http.execute(http, builder.build())
            val code = response.code
            if (code in 200..299) return response.use(read)
            val text = response.use { it.body?.string().orEmpty() }
            val retryAfter = response.header("Retry-After")
            if (Http.isRetryableStatus(code) && attempt < Http.MAX_RETRY_ATTEMPTS) {
                Cancellation.sleep(Http.backoffDelay(attempt, Http.parseRetryAfter(retryAfter)))
                attempt++
                continue
            }
            val server = serverMessage(text)
            throw BitbucketHttpException(
                code,
                "Bitbucket isteği başarısız (HTTP $code)${if (server != null) ": $server" else ""}",
            )
        }
    }

    private fun serverMessage(body: String): String? {
        val message = try {
            val parsed = JsonParser.parseString(body).obj()
            val errors = parsed.get("errors").arr().map { it.obj().str("message") }.filter { it.isNotBlank() }
            if (errors.isNotEmpty()) errors.joinToString("; ") else parsed.str("message").ifBlank { null }
        } catch (_: Exception) {
            Regex("<title>([^<]+)</title>", RegexOption.IGNORE_CASE).find(body)?.groupValues?.get(1)?.trim()
                ?: body.trim().takeIf { it.isNotEmpty() && it.length < 200 && !it.contains('<') }
        }
        return message?.let { Http.redact(it) }
    }

    private fun toPullRequest(item: JsonObject): PullRequest {
        val fromRef = item.get("fromRef").obj()
        val toRef = item.get("toRef").obj()
        val repository = toRef.get("repository").obj()
        val project = repository.get("project").obj()
        val author = item.get("author").obj().get("user").obj()
        val self = item.get("links").obj().get("self").arr().firstOrNull().obj()
        return PullRequest(
            ref = PullRequestRef(
                baseUrl = webBaseUrl,
                projectKey = project.str("key"),
                repositorySlug = repository.str("slug"),
                pullRequestId = item.long("id") ?: 0L,
            ),
            title = item.str("title"),
            description = item.str("description").ifBlank { null },
            state = item.str("state"),
            url = self.str("href"),
            authorName = author.str("displayName").ifEmpty { author.str("name") }.ifEmpty { "Bilinmiyor" },
            sourceBranch = fromRef.str("displayId").ifEmpty { fromRef.str("id") },
            destinationBranch = toRef.str("displayId").ifEmpty { toRef.str("id") },
            latestCommitHash = fromRef.str("latestCommit"),
            updatedDate = item.long("updatedDate"),
        )
    }

    companion object {
        private val API_SUFFIX = Regex("/rest/api/(?:latest|\\d+(?:\\.\\d+)*)$", RegexOption.IGNORE_CASE)
        const val MAX_CHANGED_FILES = 1000
        const val MAX_RAW_BYTES = 5 * 1024 * 1024

        fun fromSettings(): BitbucketClient {
            val settings = ReviewSettingsState.instance
            val token = SecretStore.get(SecretStore.Key.BITBUCKET_TOKEN)
                ?: throw ConfigurationError("Bitbucket kimlik bilgisi ayarlanmamış. Ayarlar → Tools → YKB AI Code Review.")
            return BitbucketClient(settings.bitbucketBaseUrl, token)
        }

        private fun encode(value: String): String =
            URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20")
    }
}
