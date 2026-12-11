package com.ykb.review.config

import com.intellij.openapi.diagnostic.Logger
import com.ykb.review.bitbucket.BitbucketClient
import com.ykb.review.util.rethrowIfControlFlow
import com.ykb.review.util.safeMessage
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap

/**
 * Talimat metninin bir katmanı. [title] modele giden başlık (VS Code ile aynı), [source] kaynağı (ortak repoda dosya
 * yolu, IDE ayarlarında "IDE genel"/"IDE repo"); inceleme sonucunda hangi kaynakların uygulandığını göstermek için.
 */
data class InstructionLayer(val title: String, val source: String, val text: String) {
    fun render(): String = "## $title\n$text"
}

/** Ortak talimat reposunun konumu (`PROJECT/slug` + dal). Dal boşsa reponun varsayılan dalı okunur. */
data class SharedRulesRepo(val projectKey: String, val slug: String, val branch: String) {
    /** Bitbucket `at` parametresi: dal belirtildiyse `refs/heads/<dal>`, boşsa varsayılan dal için boş. */
    val ref: String get() = branch.trim().takeIf { it.isNotEmpty() }?.let { "refs/heads/$it" }.orEmpty()

    /** Kullanıcıya gösterilen dal adı. */
    val branchLabel: String get() = branch.ifBlank { "varsayılan dal" }

    companion object {
        /**
         * `PROJECT/slug` biçimini veya Bitbucket'taki repo adresini (`…/projects/P/repos/r…`, kişisel repo için
         * `…/users/u/repos/r…`) çözer; boş veya geçersizse null. Kişisel repolar REST API'de `~u` projesidir.
         */
        fun parse(value: String, branch: String): SharedRulesRepo? {
            val text = value.trim()
            val resolvedBranch = branch.trim()
            if (text.contains("://")) {
                val segments = text.substringAfter("://").substringBefore('?').substringBefore('#').split('/').drop(1).filter { it.isNotEmpty() }
                val owner = segments.indices.firstOrNull { i ->
                    segments[i].lowercase() in setOf("projects", "users") &&
                        segments.getOrNull(i + 2).equals("repos", ignoreCase = true) && segments.getOrNull(i + 3) != null
                } ?: return null
                val key = if (segments[owner].equals("users", ignoreCase = true)) "~${segments[owner + 1]}" else segments[owner + 1]
                return SharedRulesRepo(key, segments[owner + 3], resolvedBranch)
            }
            val parts = text.trim('/').split('/')
            if (parts.size != 2 || parts.any { it.isBlank() }) return null
            return SharedRulesRepo(parts[0].trim(), parts[1].trim(), resolvedBranch)
        }
    }
}

/** Ortak repodan okunan katmanlar ve okunamayan (ağ, yetki) dosyalar; inceleme okunamayanlar olmadan sürer. */
data class SharedLayers(val layers: List<InstructionLayer>, val failed: List<String>)

/**
 * Bitbucket'taki ortak talimat reposundan genel / proje / repo talimatlarını okur (VS Code instructions.ts ile aynı).
 *
 * Her katman için ilk bulunan dosya kullanılır:
 * - Genel: `general.md`
 * - Proje: `projects/<PROJE>/general.md`, yoksa `projects/<PROJE>.md`
 * - Repo: `projects/<PROJE>/repos/<repo>.md`, yoksa `repos/<PROJE>/<repo>.md`
 *
 * Proje anahtarı ve repo adı önce Bitbucket'taki yazılışıyla, sonra küçük harfle denenir. Sonuçlar [ttlMs] boyunca
 * önbellekte tutulur; okuma hatasında son başarılı içerik kullanılır, inceleme düşmez.
 */
class SharedInstructions(
    private val loader: (repo: SharedRulesRepo, path: String) -> String?,
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private data class Entry(val text: String?, val fetchedAt: Long)

    private val cache = ConcurrentHashMap<String, Entry>()

    fun invalidate() = cache.clear()

    /** Repo için ortak katmanları genelden özele sırayla döner; dosyası olmayan katmanlar atlanır. */
    fun layers(repo: SharedRulesRepo, projectKey: String?, slug: String?): SharedLayers {
        val project = projectKey?.trim()?.takeIf { it.isNotEmpty() }
        val repoSlug = slug?.trim()?.takeIf { it.isNotEmpty() }
        val keys = project?.let { listOf(it, it.lowercase()).distinct() }.orEmpty()
        val slugs = repoSlug?.let { listOf(it, it.lowercase()).distinct() }.orEmpty()
        fun repoPaths(folder: (String) -> String) = keys.flatMap { key -> slugs.map { "${folder(key)}/$it.md" } }
        val candidates = buildList {
            add("Ortak talimatlar · Genel" to listOf("general.md"))
            if (project != null) {
                add("Ortak talimatlar · $project projesi" to keys.map { "projects/$it/general.md" } + keys.map { "projects/$it.md" })
                if (repoSlug != null) {
                    add("Ortak talimatlar · $repoSlug reposu" to repoPaths { "projects/$it/repos" } + repoPaths { "repos/$it" })
                }
            }
        }
        val layers = mutableListOf<InstructionLayer>()
        val failed = mutableListOf<String>()
        for ((title, paths) in candidates) {
            for (path in paths) {
                var text: String? = null
                try {
                    text = read(repo, path)?.trim()
                } catch (e: Throwable) {
                    e.rethrowIfControlFlow()
                    failed += path
                    break
                }
                if (!text.isNullOrEmpty()) {
                    layers += InstructionLayer(title, path, text)
                    break
                }
            }
        }
        return SharedLayers(layers, failed)
    }

    /** Okuma hatasında önbellekteki son içeriği döner; önbellek yoksa hatayı iletir. */
    private fun read(repo: SharedRulesRepo, path: String): String? {
        val key = "${repo.projectKey}/${repo.slug}@${repo.branch}:$path"
        val cached = cache[key]
        if (cached != null && now() - cached.fetchedAt < ttlMs) return cached.text
        return try {
            val text = loader(repo, path)
            cache[key] = Entry(text, now())
            text
        } catch (e: Throwable) {
            e.rethrowIfControlFlow()
            log.warn("Ortak talimat okunamadı ($path): ${e.safeMessage()}" + if (cached != null) " Önbellekteki sürüm kullanılıyor." else "")
            if (cached == null) throw e
            cached.text
        }
    }

    companion object {
        private val log = Logger.getInstance(SharedInstructions::class.java)
        const val DEFAULT_TTL_MS = 10 * 60 * 1000L
        private const val MAX_FETCH_BYTES = 256 * 1024

        /** Uygulama genelinde paylaşılan örnek; Bitbucket istemcisi her okumada güncel ayarlardan kurulur. */
        val instance: SharedInstructions by lazy {
            SharedInstructions({ repo, path ->
                BitbucketClient.fromSettings()
                    .getRawFile(repo.projectKey, repo.slug, path, repo.ref, MAX_FETCH_BYTES)
                    ?.toString(StandardCharsets.UTF_8)
            })
        }
    }
}
