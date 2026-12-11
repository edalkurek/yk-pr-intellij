package com.ykb.review.config

import com.intellij.openapi.diagnostic.Logger
import com.ykb.review.bitbucket.PullRequestRef
import java.net.URI

/** Modele gidecek talimat metni ve hangi kaynaklardan geldiği. */
data class ResolvedInstructions(
    val text: String,
    val sources: List<String>,
    /** Toplam uzunluk sınırı aşıldı; en genel katmanlar çıkarıldı. */
    val truncated: Boolean = false,
    /** Okunamayan ortak dosyalar (ağ, yetki); inceleme bunlar olmadan sürer. */
    val failed: List<String> = emptyList(),
) {
    /** İnceleme sonucunda gösterilecek kısa özet (örn. "general.md + projects/PAY.md + IDE genel"). */
    val summary: String? get() = sources.takeIf { it.isNotEmpty() }?.joinToString(" + ")
}

/**
 * Ortak talimat reposu ([SharedInstructions]) ile IDE ayarlarındaki talimatları VS Code eklentisiyle aynı biçimde birleştirir.
 * Sıra genelden özele (çelişkide sonraki geçerli): ortak genel → ortak proje → ortak repo → IDE genel → IDE repo.
 */
class InstructionResolver(
    private val settings: ReviewSettingsState = ReviewSettingsState.instance,
    private val shared: SharedInstructions = SharedInstructions.instance,
) {

    fun forPullRequest(ref: PullRequestRef): ResolvedInstructions =
        resolve(ref.projectKey, ref.repositorySlug, settings.repoInstructionFor(ref))

    /** Yerel depo: remote URL'lerinden Bitbucket proje/repo bilgisi çıkarılır; bulunamazsa yalnızca genel katmanlar uygulanır. */
    fun forLocal(remoteUrls: List<String>): ResolvedInstructions {
        val identity = repoIdentityForRemotes(remoteUrls, settings.bitbucketBaseUrl)
        return resolve(identity?.first, identity?.second, settings.repoInstructionForRemotes(remoteUrls))
    }

    private fun resolve(projectKey: String?, slug: String?, ideRepoInstruction: String?): ResolvedInstructions {
        val layers = mutableListOf<InstructionLayer>()
        val failed = mutableListOf<String>()
        SharedRulesRepo.parse(settings.sharedRulesRepo, settings.sharedRulesBranch)?.let { repo ->
            val result = shared.layers(repo, projectKey, slug)
            layers += result.layers
            failed += result.failed
        }
        settings.extraInstructions.trim().takeIf { it.isNotEmpty() }
            ?.let { layers += InstructionLayer("Kişisel ayarlar · Genel", "IDE genel", it) }
        ideRepoInstruction?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { layers += InstructionLayer("Kişisel ayarlar · Repo", "IDE repo", it) }
        val resolved = fitToLimit(layers).copy(failed = failed)
        if (failed.isNotEmpty()) log.warn("Ortak talimat dosyaları okunamadı (${failed.joinToString()}); inceleme bunlar olmadan sürüyor.")
        if (resolved.truncated) log.warn("Talimatlar $MAX_INSTRUCTION_CHARS karakter sınırını aştı; en genel bölümler çıkarıldı.")
        return resolved
    }

    companion object {
        private val log = Logger.getInstance(InstructionResolver::class.java)

        /** Bir istemdeki tüm talimatların üst sınırı; diff bütçesini korur (VS Code MAX_INSTRUCTION_CHARS). */
        const val MAX_INSTRUCTION_CHARS = 12_000

        /** Önce en genel katmanlar çıkarılır: bir reponun talimatları olmasının nedeni özel olanlardır. */
        fun fitToLimit(layers: List<InstructionLayer>): ResolvedInstructions {
            val kept = layers.toMutableList()
            var truncated = false
            fun render() = kept.joinToString("\n\n") { it.render() }
            while (kept.size > 1 && render().length > MAX_INSTRUCTION_CHARS) {
                kept.removeAt(0)
                truncated = true
            }
            var text = render()
            if (text.length > MAX_INSTRUCTION_CHARS) {
                text = text.substring(0, MAX_INSTRUCTION_CHARS - 1) + "…"
                truncated = true
            }
            return ResolvedInstructions(text, kept.map { it.source }, truncated)
        }

        /**
         * Git remote URL'lerinden Bitbucket `PROJECT`/`slug` çıkarır. Desteklenen biçimler:
         * `https://host/[context/]scm/proj/repo.git`, `ssh://git@host:7999/proj/repo.git`, `git@host:proj/repo.git`.
         * Bitbucket host'uyla eşleşen remote tercih edilir; kişisel (`~user`) repolar atlanır.
         */
        fun repoIdentityForRemotes(remoteUrls: List<String>, bitbucketBaseUrl: String): Pair<String, String>? {
            val bitbucketHost = try {
                URI(bitbucketBaseUrl.trim()).host?.lowercase()
            } catch (_: Exception) {
                null
            }
            val parsed = remoteUrls.mapNotNull { url -> parseRemote(url)?.let { url to it } }
            val preferred = parsed.firstOrNull { (url, _) -> bitbucketHost != null && url.lowercase().contains(bitbucketHost) }
            return (preferred ?: parsed.firstOrNull())?.second
        }

        private fun parseRemote(url: String): Pair<String, String>? {
            val raw = url.trim().removeSuffix("/").removeSuffix(".git")
            val path = when {
                raw.contains("://") -> try {
                    URI(raw).path.orEmpty()
                } catch (_: Exception) {
                    return null
                }
                raw.contains(':') -> raw.substringAfter(':') // scp biçimi: git@host:proj/repo
                else -> return null
            }
            val segments = path.split('/').filter { it.isNotEmpty() }
            if (segments.size < 2) return null
            val project = segments[segments.size - 2]
            val slug = segments.last()
            if (project.startsWith("~") || project.equals("users", ignoreCase = true)) return null
            return project.uppercase() to slug.lowercase()
        }
    }
}
