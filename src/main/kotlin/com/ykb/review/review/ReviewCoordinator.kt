package com.ykb.review.review

import com.intellij.openapi.diagnostic.Logger
import com.ykb.review.ai.ChatClient
import com.ykb.review.ai.DiffFilter
import com.ykb.review.ai.FileContext
import com.ykb.review.ai.IncrementalScope
import com.ykb.review.ai.LLMClient
import com.ykb.review.ai.ReviewContext
import com.ykb.review.ai.ReviewEngine
import com.ykb.review.ai.ReviewEngineOptions
import com.ykb.review.ai.ReviewResult
import com.ykb.review.bitbucket.BitbucketClient
import com.ykb.review.bitbucket.BitbucketRepository
import com.ykb.review.bitbucket.PullRequest
import com.ykb.review.bitbucket.PullRequestRef
import com.ykb.review.config.ConfigValidation
import com.ykb.review.config.InstructionResolver
import com.ykb.review.config.ReviewSettingsState
import com.ykb.review.util.Cancellation
import com.ykb.review.util.rethrowIfControlFlow
import com.ykb.review.util.safeMessage
import java.nio.charset.StandardCharsets

data class ReviewOutcome(
    val review: ReviewResult,
    val pullRequest: PullRequest,
    val diff: String,
    val commitHash: String,
    val published: Boolean,
    val skippedDuplicate: Boolean,
    val publication: PublicationResult? = null,
)

/** VS Code reviewCoordinator.ts karşılığı: PR inceleme ve Bitbucket'a yayın akışının tek giriş noktası. */
class ReviewCoordinator(private val settings: ReviewSettingsState = ReviewSettingsState.instance) {

    private val log = Logger.getInstance(ReviewCoordinator::class.java)

    private val publicationState = object : PublicationState {
        override fun isPublished(key: String) = settings.isPublished(key)
        override fun markPublished(key: String) = settings.markPublished(key)
    }

    fun listPullRequests(): List<PullRequest> =
        BitbucketClient.fromSettings().listOpenPullRequestsForReviewer(settings.includeOwnPullRequests)

    fun listRepositories(): List<BitbucketRepository> = BitbucketClient.fromSettings().listRepositories()

    /** Bu commit için (herhangi bir IDE/model ile) zaten yorum atılmış mı? */
    fun hasReviewFor(pr: PullRequest, client: BitbucketClient = BitbucketClient.fromSettings()): Boolean {
        val commit = pr.latestCommitHash
        if (commit.isBlank()) return false
        if (settings.isPublished(reviewKey(pr.ref, commit))) return true
        if (settings.legacyReviewedCommit(pr.ref) == commit) return true
        return client.hasComment(pr.ref) { CommentFormatter.matchesExistingReview(it, pr.ref.pullRequestId, commit) }
    }

    /** Ağ çağrısı yapmadan: bu IDE son commit için yorum yayınladı mı? (PR listesindeki rozet için.) */
    fun isReviewedLocally(pr: PullRequest): Boolean {
        val commit = pr.latestCommitHash
        if (commit.isBlank()) return false
        return settings.isPublished(reviewKey(pr.ref, commit)) || settings.legacyReviewedCommit(pr.ref) == commit
    }

    fun review(
        ref: PullRequestRef,
        pullRequest: PullRequest?,
        publish: Boolean,
        /** Önceki AI incelemesi olsa da PR'ın tamamını incele. */
        fullReview: Boolean = false,
        onProgress: ((String, Double) -> Unit)? = null,
    ): ReviewOutcome {
        Cancellation.check()
        val model = ConfigValidation.modelName(settings.modelName, "Model adı")
        val bitbucket = BitbucketClient.fromSettings()
        val llm = LLMClient.fromSettings()

        onProgress?.invoke("PR bilgileri alınıyor...", 0.02)
        val pr = pullRequest ?: bitbucket.getPullRequest(ref)
        val commitHash = pr.latestCommitHash.ifBlank { bitbucket.getLatestCommitHash(ref) }
        if (commitHash.isBlank()) throw IllegalStateException("Pull request son commit bilgisi alınamadı.")

        Cancellation.check()
        onProgress?.invoke("Bitbucket'tan diff çekiliyor...", 0.04)
        val fullDiff = bitbucket.getPullRequestDiff(ref)
        if (fullDiff.isBlank()) throw IllegalStateException("Pull request diff içeriği boş.")

        val scope = if (settings.incrementalReview && !fullReview) incrementalScope(bitbucket, ref, fullDiff, commitHash) else null
        val diff = scope?.diff ?: fullDiff

        val instructions = InstructionResolver(settings).forPullRequest(ref)
        val reviewed = if (scope != null && scope.diff.isBlank()) {
            ReviewResult(
                summary = "Son AI incelemesinden (${scope.baseCommit.take(7)}) bu yana PR'ın kendi kodunda incelenecek yeni bir değişiklik yok; yeni commit'ler yalnızca hedef daldan birleştirme veya PR diff'ine yansımayan değişiklikler içeriyor.",
                riskLevel = "low",
                finalComment = "Önceki inceleme geçerliliğini koruyor.",
            )
        } else {
            onProgress?.invoke("Değişikliklerin çevresindeki kod okunuyor...", 0.06)
            val fileContext = FileContext.collect(diff, settings.contextLines, settings.enclosingContext) { path ->
                Cancellation.check()
                bitbucket.getRawFile(ref.projectKey, ref.repositorySlug, path, commitHash)?.toString(StandardCharsets.UTF_8)
            }
            Cancellation.check()
            ReviewEngine.review(
                ChatClient { model, messages -> llm.chat(model, messages) },
                DiffFilter.maskSecrets(diff),
                ReviewContext(
                    title = pr.title,
                    description = pr.description,
                    sourceBranch = pr.sourceBranch,
                    targetBranch = pr.destinationBranch,
                    extraInstructions = instructions.text,
                ),
                ReviewEngineOptions(
                    fastModel = model,
                    complexModel = model,
                    maxChunkChars = ReviewSettingsState.DEFAULT_MAX_CHUNK_CHARS,
                    failOnChunkError = false,
                    minConfidence = settings.minConfidence,
                    fileContext = { files -> DiffFilter.maskSecrets(FileContext.format(fileContext, files, ReviewSettingsState.DEFAULT_MAX_CHUNK_CHARS / 4)) },
                    verificationMinScore = settings.verificationMinScore.takeIf { settings.verificationEnabled },
                    synthesizeSummary = true,
                    onVerificationError = { e ->
                        log.warn("PR #${ref.pullRequestId}: bulgu doğrulaması yapılamadı, bulgular doğrulanmadan kullanılıyor (${e.safeMessage()}).")
                    },
                    onChunkError = { e, index, total ->
                        log.warn("PR #${ref.pullRequestId}: AI review parçası ${index + 1}/$total başarısız: ${e.safeMessage()}")
                    },
                    onProgress = onProgress,
                ),
            )
        }
        val review = reviewed.copy(
            instructionSources = instructions.summary,
            incremental = scope?.let { IncrementalScope(it.baseCommit, commitHash) },
        )
        review.verification?.let { v ->
            log.info("PR #${ref.pullRequestId}: ${v.checked} bulgu doğrulandı; ${v.dropped} bulgu diff ile çeliştiği için atıldı, ${v.suppressed} bulgu düşük puan (< ${v.minScore}) nedeniyle yayımlanmayacak.")
        }
        Cancellation.check()

        val outcome = ReviewOutcome(review, pr, diff, commitHash, published = false, skippedDuplicate = false)
        return if (publish) publish(outcome, bitbucket) else outcome
    }

    /** Daha önce yalnızca IDE'de gösterilmiş bir sonucu Bitbucket'a yayınlar. */
    fun publish(outcome: ReviewOutcome, client: BitbucketClient = BitbucketClient.fromSettings()): ReviewOutcome {
        val ref = outcome.pullRequest.ref
        val key = reviewKey(ref, outcome.commitHash)
        if (settings.isPublished(key)) {
            log.info("PR #${ref.pullRequestId}: aynı commit için yorum zaten mevcut.")
            return outcome.copy(skippedDuplicate = true)
        }
        val existingComments = client.listComments(ref).filter { !it.deleted }.map { it.text }
        if (existingComments.any { CommentFormatter.matchesExistingReview(it, ref.pullRequestId, outcome.commitHash) }) {
            log.info("PR #${ref.pullRequestId}: aynı commit için yorum zaten mevcut.")
            return outcome.copy(skippedDuplicate = true)
        }
        if (client.getLatestCommitHash(ref) != outcome.commitHash) {
            throw IllegalStateException("PR inceleme sırasında değişti. Güncel commit için yeniden inceleme başlatın.")
        }
        val marker = CommentFormatter.createMarker(
            ref.pullRequestId,
            outcome.commitHash,
            outcome.review.modelUsed ?: settings.modelName,
        )
        val publication = PublishService.publish(
            client, ref, outcome.review, outcome.diff, key, marker, publicationState,
            existingComments = existingComments,
            reviewKey = CommentFormatter.markerKey(ref.pullRequestId, outcome.commitHash),
        ) { finding ->
            val reason = when {
                finding.line == null -> "Model geçerli satır konumu döndürmedi."
                finding.side == null -> "Taraf bilgisi eksik; konum diff üzerinde tek bir satırla eşleştirilemedi."
                else -> "Dosya, satır ve taraf bilgisi diff üzerinde bulunamadı."
            }
            log.info("PR #${ref.pullRequestId}: satır yorumu genel yoruma alındı (${finding.file}:${finding.line}:${finding.side}). $reason")
        }
        settings.markPublished(key)
        if (publication.supersededBy != null) {
            log.info("PR #${ref.pullRequestId}: bir ekip arkadaşının aynı commit için incelemesi daha önce yayımlandı (yorum #${publication.supersededBy}); bu incelemenin yorumları geri alındı.")
            return outcome.copy(skippedDuplicate = true)
        }
        if (publication.skippedExisting > 0) {
            log.info("PR #${ref.pullRequestId}: ${publication.skippedExisting} bulgu daha önce yorum yazılmış satırlarda olduğu için tekrar yazılmadı.")
        }
        log.info("PR #${ref.pullRequestId}: ${publication.inlineComments} satır yorumu ve 1 genel yorum yayımlandı.")
        return outcome.copy(published = true, publication = publication)
    }

    private data class Scope(val baseCommit: String, val diff: String)

    /**
     * PR diff'inin, bu commit dışındaki önceki AI incelemesinden bu yana değişen kısmı; tam inceleme gerekiyorsa null
     * (önceki inceleme yok, commit artık yok, aralık kısaltılmış).
     */
    private fun incrementalScope(bitbucket: BitbucketClient, ref: PullRequestRef, fullDiff: String, commitHash: String): Scope? {
        val comments = try {
            bitbucket.listComments(ref)
        } catch (e: Throwable) {
            e.rethrowIfControlFlow()
            log.warn("PR #${ref.pullRequestId}: önceki incelemeler okunamadı, tam inceleme yapılıyor (${e.safeMessage()}).")
            return null
        }
        val baseCommit = Incremental.previousReviewedCommit(comments, ref.pullRequestId, commitHash) ?: return null
        return try {
            val changes = Incremental.rangeChangesFromServerDiff(
                bitbucket.getCommitRangeDiff(ref.projectKey, ref.repositorySlug, baseCommit, commitHash),
            )
            if (changes == null) {
                log.info("PR #${ref.pullRequestId}: ${baseCommit.take(7)} sonrası değişiklikler çok büyük; tam inceleme yapılıyor.")
                return null
            }
            val filtered = Incremental.filterDiffToChanges(fullDiff, changes)
            log.info("PR #${ref.pullRequestId}: artımlı inceleme ${baseCommit.take(7)} → ${commitHash.take(7)} (${filtered.files.size} dosya).")
            Scope(baseCommit, filtered.diff)
        } catch (e: Throwable) {
            e.rethrowIfControlFlow()
            log.info("PR #${ref.pullRequestId}: önceki incelenen commit (${baseCommit.take(7)}) ile karşılaştırılamadı, tam inceleme yapılıyor (${e.safeMessage()}).")
            null
        }
    }

    private fun reviewKey(ref: PullRequestRef, commitHash: String): String =
        "publishedReview:${ReviewSettingsState.repoKey(ref.baseUrl, ref.projectKey, ref.repositorySlug)}#${ref.pullRequestId}@$commitHash"
}
