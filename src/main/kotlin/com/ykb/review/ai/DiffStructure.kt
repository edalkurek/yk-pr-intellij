package com.ykb.review.ai

/** Tek bir hunk: `@@ … @@` satırı ve hunk'ın tüm satırları (sondaki satır sonu olmadan). */
data class DiffHunk(
    val text: String,
    val oldStart: Int,
    val oldCount: Int,
    val newStart: Int,
    val newCount: Int,
)

/** Tek dosyanın diff bölümü. [path] yeni yol (silinen dosyada eski yol); [header] ilk hunk'tan önceki satırlar. */
data class DiffFileSection(
    val path: String,
    val header: String,
    val hunks: List<DiffHunk>,
)

/** VS Code diffStructure.ts karşılığı: unified diff'i dosya bölümlerine ve hunk'lara ayırır, geri birleştirir. */
object DiffStructure {

    private val HUNK_HEADER = Regex("^@@ -(\\d+)(?:,(\\d+))? \\+(\\d+)(?:,(\\d+))? @@")
    private val LINE_SPLIT = Regex("\r?\n")

    /** İlk dosyadan önceki metin atılır. */
    fun parse(diff: String): List<DiffFileSection> {
        val sections = mutableListOf<DiffFileSection>()
        var header: MutableList<String>? = null
        var hunks = mutableListOf<DiffHunk>()
        var hunkLines: MutableList<String>? = null

        fun closeHunk() {
            val lines = hunkLines ?: return
            val match = HUNK_HEADER.find(lines[0])!!
            hunks.add(
                DiffHunk(
                    text = lines.joinToString("\n").trimEnd('\n'),
                    oldStart = match.groupValues[1].toInt(),
                    oldCount = match.groups[2]?.value?.toInt() ?: 1,
                    newStart = match.groupValues[3].toInt(),
                    newCount = match.groups[4]?.value?.toInt() ?: 1,
                ),
            )
            hunkLines = null
        }

        fun closeFile() {
            closeHunk()
            val lines = header ?: return
            val text = lines.joinToString("\n")
            sections.add(DiffFileSection(sectionPath(text), text, hunks.toList()))
            header = null
        }

        for (line in diff.split(LINE_SPLIT)) {
            when {
                line.startsWith("diff --git ") -> {
                    closeFile()
                    header = mutableListOf(line)
                    hunks = mutableListOf()
                }
                header == null -> Unit
                HUNK_HEADER.containsMatchIn(line) && line.startsWith("@@") -> {
                    closeHunk()
                    hunkLines = mutableListOf(line)
                }
                hunkLines != null -> hunkLines!!.add(line)
                else -> header!!.add(line)
            }
        }
        closeFile()
        return sections
    }

    /** Bölümleri yeniden unified diff'e çevirir; sonuç satır sonuyla biter. */
    fun render(sections: List<DiffFileSection>): String {
        if (sections.isEmpty()) return ""
        return sections.joinToString("\n") { section ->
            (listOf(section.header) + section.hunks.map { it.text }).joinToString("\n")
        } + "\n"
    }

    /** `+++`/`---` başlıklarından dosya yolu; ikili/mod değişikliğinde `diff --git` satırından. */
    fun sectionPath(header: String): String {
        var oldPath = ""
        var newPath = ""
        for (text in header.split(LINE_SPLIT)) {
            if (text.startsWith("--- ")) oldPath = DiffLocations.headerPath(text.substring(4), "a/", "src://")
            else if (text.startsWith("+++ ")) newPath = DiffLocations.headerPath(text.substring(4), "b/", "dst://")
        }
        if (newPath.isNotEmpty() || oldPath.isNotEmpty()) return newPath.ifEmpty { oldPath }
        return DiffSections.fileFromHeader(header).orEmpty()
    }

    /** a/, b/, src://, dst:// öneklerini ve ./ başlangıcını kaldırır. */
    fun normalizePath(path: String): String =
        path.replace('\\', '/').removePrefix("./").replace(DiffLocations.PATH_PREFIX, "")
}
