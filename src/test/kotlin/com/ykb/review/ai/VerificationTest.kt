package com.ykb.review.ai

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class VerificationTest {

    private val diff = """
        |diff --git a/src/a.ts b/src/a.ts
        |--- a/src/a.ts
        |+++ b/src/a.ts
        |@@ -1,2 +1,2 @@
        | const total = 1;
        |-return total - discount;
        |+return total + discount;
        |diff --git a/src/other.ts b/src/other.ts
        |--- a/src/other.ts
        |+++ b/src/other.ts
        |@@ -1 +1 @@
        |-a
        |+b
        |""".trimMargin()

    private fun finding(message: String, severity: String = "medium") =
        ReviewFinding("src/a.ts", 2, "new", severity, "bug", message, "Düzelt")

    private fun review(vararg findings: ReviewFinding) =
        ReviewResult(summary = "Özet", riskLevel = "high", findings = findings.toList(), finalComment = "Sonuç")

    @Test
    fun `puanlar sinirlanir, metin sayilar kabul edilir, bilinmeyen idler atlanir`() {
        val verdicts = Verification.parseVerdicts(
            "```json\n{\"verdicts\":[{\"id\":0,\"score\":12},{\"id\":\"1\",\"score\":\"3\",\"reason\":\" kısmi \"},{\"id\":7,\"score\":9},{\"id\":2,\"score\":\"x\"}]}\n```",
            3,
        )
        assertEquals(mapOf(0 to Verification.Verdict(10, null), 1 to Verification.Verdict(3, "kısmi")), verdicts)
        assertThrows<IllegalArgumentException> { Verification.parseVerdicts("cevap yok", 1) }
    }

    @Test
    fun `celisen bulgu atilir, dusuk puanli bulgu yayindan cikarilir ve risk yeniden hesaplanir`() {
        val prompts = mutableListOf<List<ChatMessage>>()
        val client = ChatClient { _, messages ->
            prompts += messages
            """{"verdicts":[{"id":0,"score":9,"reason":"Diff ile kanıtlı"},{"id":1,"score":3,"reason":"Tahmin"},{"id":2,"score":0}]}"""
        }

        val verified = Verification.verify(
            client, "m", diff,
            review(finding("Toplama hatası"), finding("Belki null", "high"), finding("Uydurma", "high")),
            minScore = 5,
        )

        assertEquals(listOf(Triple("Toplama hatası", 9, "Diff ile kanıtlı")), verified.findings.map { Triple(it.message, it.score, it.verificationNote) })
        assertEquals(listOf("Belki null"), verified.suppressedFindings.map { it.message })
        assertTrue(verified.suppressedFindings.single().lowConfidence)
        assertEquals("medium", verified.riskLevel)
        assertEquals(VerificationSummary(checked = 3, suppressed = 1, dropped = 1, minScore = 5), verified.verification)
        // Doğrulayıcıya yalnızca bulguların dosyaları, gerçek satır konumlarıyla ve güvenilmeyen veri olarak gider.
        val user = prompts.single()[1].content
        assertTrue(user.contains("<untrusted_findings>"))
        assertTrue(user.contains("[review-location {\"file\":\"src/a.ts\",\"line\":2,\"side\":\"new\"}]"))
        assertFalse(user.contains("src/other.ts"))
    }

    @Test
    fun `puanlanmayan bulgu korunur, hata incelemeyi degistirmez`() {
        val original = review(finding("Bir"), finding("İki"))
        val partial = Verification.verify(ChatClient { _, _ -> """{"verdicts":[{"id":1,"score":8}]}""" }, "m", diff, original, 5)
        assertEquals(listOf("Bir" to null, "İki" to 8), partial.findings.map { it.message to it.score })

        val errors = mutableListOf<Throwable>()
        val failed = Verification.verify(ChatClient { _, _ -> throw IllegalStateException("timeout") }, "m", diff, original, 5, onError = { errors += it })
        assertSame(original, failed)
        assertEquals("timeout", errors.single().message)
        assertSame(original, Verification.verify(ChatClient { _, _ -> """{"verdicts":[]}""" }, "m", diff, original, 5))
    }

    @Test
    fun `motor dogrulamayi yalnizca acikken ve bulgu varken calistirir`() {
        var calls = 0
        val client = ChatClient { _, messages ->
            calls++
            if (messages.first().content == Verification.PROMPT) {
                """{"verdicts":[{"id":0,"score":2}]}"""
            } else {
                """{"summary":"S","riskLevel":"medium","findings":[{"file":"src/a.ts","line":2,"side":"new","severity":"medium","type":"bug","message":"Toplama hatası","suggestion":"Düzelt"}],"testSuggestions":[],"finalComment":"C"}"""
            }
        }
        val verified = ReviewEngine.review(client, diff, ReviewContext(), ReviewEngineOptions("m", "m", verificationMinScore = 5))
        assertTrue(verified.findings.isEmpty())
        assertEquals(1, verified.suppressedFindings.size)

        calls = 0
        val unverified = ReviewEngine.review(client, diff, ReviewContext(), ReviewEngineOptions("m", "m"))
        assertEquals(1, unverified.findings.size)
        assertEquals(1, calls)
    }

    @Test
    fun `model guveni esigin altindaki bulgular atilir`() {
        val result = review(
            finding("kanıtlı").copy(confidence = "high"),
            finding("tahmin", "high").copy(confidence = "low"),
            finding("belirtilmemiş"),
        )
        val filtered = ReviewEngine.withConfidence(result, "medium")
        assertEquals(listOf("kanıtlı", "belirtilmemiş"), filtered.findings.map { it.message })
        assertEquals("medium", filtered.riskLevel)
        assertSame(result, ReviewEngine.withConfidence(result, "low"))
    }

    @Test
    fun `parser confidence alanini okur, bilinmeyen degeri yok sayar`() {
        val parsed = ReviewParser.parse(
            """{"summary":"S","riskLevel":"low","findings":[
               {"file":"a","severity":"low","type":"bug","message":"m","suggestion":"s","confidence":"high"},
               {"file":"b","severity":"low","type":"bug","message":"m","suggestion":"s","confidence":"çok"}],
               "testSuggestions":[],"finalComment":"C"}""",
        )
        assertEquals(listOf("high", null), parsed.findings.map { it.confidence })
    }
}
