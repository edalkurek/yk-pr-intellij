package com.ykb.review.review

import com.google.gson.JsonParser
import com.ykb.review.ai.DiffStructure
import com.ykb.review.ai.IncrementalScope
import com.ykb.review.ai.ReviewResult
import com.ykb.review.bitbucket.PullRequestComment
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class IncrementalTest {

    private val diff = listOf(
        "diff --git src://a.ts dst://a.ts",
        "--- src://a.ts",
        "+++ dst://a.ts",
        "@@ -1,3 +1,3 @@",
        " one",
        "-two",
        "+TWO",
        " three",
        "@@ -40,2 +40,3 @@",
        " forty",
        "+inserted",
        " forty-one",
        "diff --git src://b.ts dst://b.ts",
        "--- src://b.ts",
        "+++ dst://b.ts",
        "@@ -5 +5 @@",
        "-x",
        "+y",
        "",
    ).joinToString("\n")

    @Test
    fun `diff bolumleri hunk koordinatlariyla ayrilir ve geri birlesir`() {
        val sections = DiffStructure.parse(diff)
        assertEquals(
            listOf("a.ts" to listOf(1 to 3, 40 to 3), "b.ts" to listOf(5 to 1)),
            sections.map { s -> s.path to s.hunks.map { it.newStart to it.newCount } },
        )
        assertEquals(diff, DiffStructure.render(sections))
    }

    @Test
    fun `onceki incelenen commit ayni PR'in baska commit'ine ait en yeni marker'dir`() {
        val comments = listOf(
            PullRequestComment(3, "x\n[//]: # (bitbucket-ai-review:pr=7:commit=aaa:model=m)", false),
            PullRequestComment(9, "<!-- bitbucket-ai-review:pr=7:commit=bbb:model=qwen -->", false),
            PullRequestComment(12, "[//]: # (bitbucket-ai-review:pr=7:commit=head:model=m)", false),
            PullRequestComment(15, "[//]: # (bitbucket-ai-review:pr=8:commit=ccc:model=m)", false),
            PullRequestComment(20, "[//]: # (bitbucket-ai-review:pr=7:commit=ddd:model=m)", true),
            PullRequestComment(21, "[//]: # (bitbucket-ai-review:line=abc)", false),
        )
        assertEquals("bbb", Incremental.previousReviewedCommit(comments, 7, "head"))
        assertNull(Incremental.previousReviewedCommit(comments.subList(2, 3), 7, "head"))
    }

    @Test
    fun `yalnizca son incelemeden sonra degisen satirlara dokunan hunklar kalir`() {
        val changes = Incremental.rangeChangesFromServerDiff(
            JsonParser.parseString(
                """{"diffs":[
                  {"source":{"toString":"a.ts"},"destination":{"toString":"a.ts"},"hunks":[{"segments":[
                    {"type":"CONTEXT","lines":[{"source":39,"destination":40}]},
                    {"type":"ADDED","lines":[{"source":40,"destination":41}]}]}]},
                  {"source":{"toString":"c.ts"},"destination":{"toString":"c.ts"},"hunks":[{"segments":[
                    {"type":"REMOVED","lines":[{"source":2,"destination":2}]}]}]}]}""",
            ),
        )!!
        val filtered = Incremental.filterDiffToChanges(diff, changes)
        assertEquals(listOf("a.ts"), filtered.files)
        assertTrue(filtered.diff.contains("@@ -40,2 +40,3 @@\n forty\n+inserted"))
        assertFalse(filtered.diff.contains("TWO") || filtered.diff.contains("b.ts"))
    }

    @Test
    fun `kisaltilmis aralik ve silinen dosya temkinli islenir`() {
        assertNull(Incremental.rangeChangesFromServerDiff(JsonParser.parseString("""{"truncated":true,"diffs":[]}""")))
        assertNull(
            Incremental.rangeChangesFromServerDiff(
                JsonParser.parseString("""{"diffs":[{"destination":{"toString":"a.ts"},"hunks":[{"segments":[{"type":"ADDED","truncated":true,"lines":[]}]}]}]}"""),
            ),
        )
        val deleted = Incremental.rangeChangesFromServerDiff(
            JsonParser.parseString("""{"diffs":[{"source":{"toString":"b.ts"},"hunks":[{"segments":[{"type":"REMOVED","lines":[{"source":1}]}]}]}]}"""),
        )!!
        assertEquals(true, deleted["b.ts"]?.whole)
        assertTrue(Incremental.filterDiffToChanges(diff, deleted).diff.contains("+y"))
        assertEquals("", Incremental.filterDiffToChanges(diff, emptyMap()).diff)
    }

    @Test
    fun `artimli incelemede genel yorum kapsami belirtir`() {
        val review = ReviewResult(summary = "Özet", riskLevel = "low", finalComment = "Sonuç", incremental = IncrementalScope("1234567890", "abcdefabcd"))
        assertTrue(CommentFormatter.formatReviewComment(review).contains("**Kapsam:** Son AI incelemesinden bu yana değişen kısımlar (`1234567` → `abcdefa`)"))
        assertFalse(CommentFormatter.formatReviewComment(review.copy(incremental = null)).contains("Kapsam"))
    }
}
