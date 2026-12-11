package com.ykb.review.review

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.ykb.review.ai.DiffFileSection
import com.ykb.review.ai.DiffStructure
import com.ykb.review.bitbucket.PullRequestComment
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/** İki commit arasında değişen yeni taraf satır konumları (dosya bazında). [whole]: dosyanın tamamı değişmiş sayılır. */
data class FileRangeChanges(val lines: Set<Int>, val whole: Boolean)

/** VS Code incremental.ts karşılığı: önceki AI incelemesinden bu yana değişen kısımların bulunması. */
object Incremental {

    private val MARKER = Regex("bitbucket-ai-review:pr=([^:\\s)]+):commit=([^:\\s)]+):")

    /**
     * Bu PR'ın [currentCommit] dışındaki en son AI incelemesinin commit'i; her eklentinin genel yorumuna yazdığı
     * gizli marker'lardan okunur (model, IDE veya ekip üyesi fark etmez).
     */
    fun previousReviewedCommit(comments: List<PullRequestComment>, pullRequestId: Long, currentCommit: String): String? =
        comments.asSequence()
            .filter { !it.deleted }
            .mapNotNull { comment ->
                val match = MARKER.find(comment.text) ?: return@mapNotNull null
                if (decode(match.groupValues[1]) != pullRequestId.toString()) return@mapNotNull null
                val commit = decode(match.groupValues[2])
                if (commit.isEmpty() || commit == currentCommit) null else comment.id to commit
            }
            .maxByOrNull { it.first }
            ?.second

    private fun decode(value: String): String = try {
        URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8)
    } catch (_: IllegalArgumentException) {
        value
    }

    private fun touches(section: DiffFileSection, changes: FileRangeChanges): DiffFileSection {
        if (changes.whole || section.hunks.isEmpty()) return section
        return section.copy(hunks = section.hunks.filter { hunk ->
            // Yalnızca silme içeren hunk'ta newCount 0'dır ve newStart ile newStart + 1 arasında durur.
            val first = hunk.newStart
            val last = if (hunk.newCount == 0) hunk.newStart + 1 else hunk.newStart + hunk.newCount - 1
            changes.lines.any { it >= first - 1 && it <= last + 1 }
        })
    }

    data class Filtered(val diff: String, val files: List<String>)

    /**
     * PR diff'inin, önceki incelemeden bu yana değişen satırlarla örtüşen hunk'larını tutar. Hunk'lar PR koordinatlarını
     * korur, böylece bulgular yine PR diff'ine bağlanır. Hedef daldan birleştirilen değişiklikler PR diff'inde olmadığı
     * için hiçbir zaman incelenmez.
     */
    fun filterDiffToChanges(diff: String, changes: Map<String, FileRangeChanges>): Filtered {
        val kept = mutableListOf<DiffFileSection>()
        for (section in DiffStructure.parse(diff)) {
            val fileChanges = changes[DiffStructure.normalizePath(section.path)] ?: continue
            val filtered = touches(section, fileChanges)
            if (filtered.hunks.isNotEmpty() || section.hunks.isEmpty()) kept.add(filtered)
        }
        return Filtered(DiffStructure.render(kept), kept.map { DiffStructure.normalizePath(it.path) })
    }

    /**
     * Bitbucket Server JSON diff'ini (`/commits/{until}/diff?since={since}`) okur. Sunucu kısalttıysa null döner:
     * eksik bir aralık değişiklikleri incelemeden saklayabilir.
     */
    fun rangeChangesFromServerDiff(json: JsonElement?): Map<String, FileRangeChanges>? {
        val root = json?.takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject()
        if (root.flag("truncated")) return null
        val lines = LinkedHashMap<String, MutableSet<Int>>()
        val whole = HashSet<String>()
        for (value in root.array("diffs")) {
            val diff = value.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            if (diff.flag("truncated")) return null
            val destination = pathOf(diff.get("destination"))
            val path = destination ?: pathOf(diff.get("source")) ?: continue
            val set = lines.getOrPut(path) { HashSet() }
            if (destination == null) whole.add(path)
            val hunks = diff.array("hunks")
            // İkili veya yalnızca mod değişikliği: eşlenecek satır yok, dosyanın tamamı değişmiş sayılır.
            if (hunks.isEmpty()) whole.add(path)
            for (hunkValue in hunks) {
                val hunk = hunkValue.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                if (hunk.flag("truncated")) return null
                for (segmentValue in hunk.array("segments")) {
                    val segment = segmentValue.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                    if (segment.flag("truncated")) return null
                    val type = segment.get("type")?.takeIf { it.isJsonPrimitive }?.asString
                    if (type != "ADDED" && type != "REMOVED") continue
                    for (lineValue in segment.array("lines")) {
                        val line = lineValue.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                        // Silinen satırlar, silindikleri hedef konumu bildirir.
                        val destinationLine = line.get("destination")
                            ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asInt ?: continue
                        if (destinationLine > 0) set.add(destinationLine)
                    }
                }
            }
        }
        return lines.mapValues { (path, set) -> FileRangeChanges(set, path in whole) }
    }

    private fun JsonObject.flag(name: String): Boolean =
        get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean == true

    private fun JsonObject.array(name: String): List<JsonElement> =
        get(name)?.takeIf { it.isJsonArray }?.asJsonArray?.toList().orEmpty()

    private fun pathOf(value: JsonElement?): String? {
        val obj = value?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        val path = obj.get("toString")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
        return path?.takeIf { it.isNotEmpty() }?.let { DiffStructure.normalizePath(it) }
    }
}
