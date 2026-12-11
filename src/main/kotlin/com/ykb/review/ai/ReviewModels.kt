package com.ykb.review.ai

object ReviewConstants {
    val RISK_LEVELS = listOf("low", "medium", "high")
    val FINDING_TYPES = listOf("bug", "security", "performance", "readability", "test", "architecture")
    const val PR_SUMMARY_LIMIT = 1000
    const val FINAL_COMMENT_LIMIT = 1000

    fun riskScore(level: String): Int = when (level) {
        "high" -> 2
        "medium" -> 1
        else -> 0
    }

    /** Bulguların en yüksek önem seviyesi; bulgu yoksa "low" (riskLevel tanımı). */
    fun highestSeverity(findings: List<ReviewFinding>): String =
        findings.maxByOrNull { riskScore(it.severity) }?.severity ?: "low"
}

data class ReviewFinding(
    val file: String,
    val line: Int? = null,
    val side: String? = null, // "new" | "old" | null
    val severity: String,     // "low" | "medium" | "high"
    val type: String,         // ReviewConstants.FINDING_TYPES
    val message: String,
    val suggestion: String,
    /** Kanıtın gücü ("low" | "medium" | "high"); model belirtmediyse null. */
    val confidence: String? = null,
    /** Doğrulama geçişinin 0–10 puanı; doğrulanmadıysa null. */
    val score: Int? = null,
    /** Doğrulama geçişinin puan gerekçesi. */
    val verificationNote: String? = null,
    /** Doğrulama puanı eşiğin altında kaldı: IDE'de gösterilir, varsayılan olarak yayımlanmaz. */
    val lowConfidence: Boolean = false,
)

/** Doğrulama geçişinin sonucu (VS Code VerificationSummary karşılığı). */
data class VerificationSummary(
    /** Puanlanan bulgu sayısı. */
    val checked: Int,
    /** Eşiğin altında kalıp yayından çıkarılan bulgu sayısı. */
    val suppressed: Int,
    /** 0 puan alıp (diff ile çelişen) tamamen atılan bulgu sayısı. */
    val dropped: Int,
    val minScore: Int,
)

/** Artımlı inceleme: yalnızca [baseCommit] (önceki AI incelemesi) sonrası değişiklikler incelendi. */
data class IncrementalScope(val baseCommit: String, val headCommit: String)

data class ReviewResult(
    val summary: String,
    val riskLevel: String,
    val findings: List<ReviewFinding> = emptyList(),
    val testSuggestions: List<String> = emptyList(),
    val finalComment: String,
    /** Hangi model(ler)in kullanıldığı (yalnızca IDE içinde gösterilir). */
    val modelUsed: String? = null,
    /** Uygulanan talimat kaynakları (yalnızca IDE içinde gösterilir), örn. "Ortak genel + IDE repo". */
    val instructionSources: String? = null,
    /** Doğrulama puanı eşiğin altında kalan bulgular: IDE'de gösterilir, yayımlanmaz. */
    val suppressedFindings: List<ReviewFinding> = emptyList(),
    val verification: VerificationSummary? = null,
    val incremental: IncrementalScope? = null,
)

data class ReviewContext(
    val title: String? = null,
    val description: String? = null,
    val sourceBranch: String? = null,
    val targetBranch: String? = null,
    val chunkLabel: String? = null,
    val files: List<String> = emptyList(),
    val extraInstructions: String? = null,
    /** Değişikliklerin çevresindeki numaralı dosya satırları (PR sonrası hali); yoksa null. */
    val fileContext: String? = null,
)

data class ChatMessage(val role: String, val content: String)
