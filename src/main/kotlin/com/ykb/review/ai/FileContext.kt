package com.ykb.review.ai

import com.ykb.review.util.rethrowIfControlFlow

/**
 * VS Code fileContext.ts karşılığı: her değişikliğin çevresini PR sonrası dosyadan numaralı satırlar olarak toplar;
 * model değişikliği dokunduğu kodla birlikte değerlendirebilsin diye. Anahtarlar depo yollarıdır.
 */
object FileContext {

    private const val DEFAULT_MAX_FILES = 40
    private const val DEFAULT_MAX_FILE_CHARS = 400_000

    /** Bütün olarak gösterilen en uzun çevreleyen blok; daha uzunsa yalnızca imzası eklenir. */
    const val MAX_ENCLOSING_LINES = 150

    /** Bir değişikliğin ne kadar yukarısında bildirim aranır. */
    private const val MAX_DECLARATION_SCAN = 400

    private val LINE_SPLIT = Regex("\r?\n")

    private val CONTROL_KEYWORDS = Regex(
        "^(?:if|else|for|foreach|while|do|switch|when|case|catch|try|finally|return|throw|new|await|yield|synchronized|using|lock|with|elif|except|match|select|from|where)\\b",
    )
    private val COMMENT_START = Regex("^(?://|/\\*|\\*|#(?!\\[))")
    private val DECLARATION_PATTERNS = listOf(
        // Anahtar kelimeyle başlayan bildirimler (Kotlin, Python, Go, Rust, Swift, JS/TS, Java/C# tipleri).
        Regex(
            "^(?:(?:public|private|protected|internal|static|final|abstract|sealed|open|override|suspend|inline|operator|infix|tailrec|data|inner|async|export|default|declare|readonly|unsafe|pub(?:\\([^)]*\\))?|partial|virtual|extern)\\s+)*" +
                "(?:fun|def|func|fn|function\\*?|class|interface|enum|object|record|struct|trait|impl|module|namespace|constructor|init)\\b",
        ),
        // İsme bağlanan arrow function / function expression.
        Regex("^(?:export\\s+)?(?:const|let|var|val)\\s+[\\w$]+(?:\\s*:[^=]+)?\\s*=\\s*(?:async\\s+)?(?:function\\b|\\([^)]*\\)\\s*(?::[^=]+)?=>|[\\w$]+\\s*=>)"),
        // Niteleyicili Java/C#/TS üyeleri: `public Foo<Bar> name(`.
        Regex(
            "^(?:@[\\w.]+(?:\\([^)]*\\))?\\s+)*(?:(?:public|private|protected|internal|static|final|abstract|synchronized|native|default|override|virtual|async|sealed|partial|readonly|unsafe|extern|new)\\s+)+" +
                "[\\w$<>\\[\\],.?\\s]*?[\\w$]+\\s*\\(",
        ),
        // Niteleyicisiz üyeler: `Type name(…) {`, `name(…) {`, `name(…): Type {`.
        Regex("^(?:[\\w$<>\\[\\],.?]+\\s+)?[\\w$]+\\s*\\([^;]*\\)\\s*(?::\\s*[^{;=]+)?(?:throws\\s+[\\w.,\\s]+)?\\{?\\s*$"),
    )
    private val ANNOTATION = Regex("^\\s*@[\\w.]+")
    private val STRINGS_AND_LINE_COMMENT = Regex("\"(?:\\\\.|[^\"\\\\])*\"|'(?:\\\\.|[^'\\\\])*'|`(?:\\\\.|[^`\\\\])*`|//.*$")
    private val BODY_OPENER = Regex("[{:]\\s*(?://.*)?$")

    private data class FileChanges(val windows: List<IntRange>, val runs: List<IntRange>)

    private fun toRuns(numbers: Collection<Int>, padding: Int): List<IntRange> {
        val merged = mutableListOf<IntRange>()
        for (line in numbers.toSortedSet()) {
            val start = maxOf(1, line - padding)
            val end = line + padding
            val last = merged.lastOrNull()
            if (last != null && start <= last.last + 1) merged[merged.size - 1] = last.first..maxOf(last.last, end)
            else merged.add(start..end)
        }
        return merged
    }

    private fun changedWindows(diff: String, contextLines: Int): Map<String, FileChanges> {
        val all = LinkedHashMap<String, MutableList<Int>>()
        val added = HashMap<String, MutableList<Int>>()
        for (location in DiffLocations.diffLineLocations(diff)) {
            if (location.side != "new") continue
            all.getOrPut(location.path) { mutableListOf() }.add(location.line)
            if (location.lineType == "ADDED") added.getOrPut(location.path) { mutableListOf() }.add(location.line)
        }
        return all.mapValues { (file, lines) ->
            FileChanges(toRuns(lines, contextLines), toRuns(added[file]?.takeIf { it.isNotEmpty() } ?: lines, 0))
        }
    }

    private fun indentOf(line: String): Int {
        var width = 0
        for (c in line) {
            when (c) {
                ' ' -> width++
                '\t' -> width += 4
                else -> return width
            }
        }
        return width
    }

    private fun isDeclaration(line: String): Boolean {
        val text = line.trim()
        if (text.isEmpty() || CONTROL_KEYWORDS.containsMatchIn(text) || COMMENT_START.containsMatchIn(text)) return false
        return DECLARATION_PATTERNS.any { it.containsMatchIn(text) }
    }

    /** [start] satırında açılan bloğun son satırı (1 tabanlı): süslü parantez eşleşmesi, yoksa girinti (Python vb.). */
    private fun blockEnd(lines: List<String>, start: Int): Int? {
        val firstLines = lines.subList(start - 1, minOf(lines.size, start + 4)).joinToString("\n")
        if (firstLines.contains('{')) {
            var depth = 0
            var opened = false
            var index = start - 1
            while (index < lines.size && index < start - 1 + MAX_DECLARATION_SCAN * 2) {
                // Bildirimlerin yakınındaki metin/yorum içi parantezler göz ardı edilebilecek kadar seyrek.
                val code = lines[index].replace(STRINGS_AND_LINE_COMMENT, "")
                for (c in code) {
                    if (c == '{') {
                        depth++
                        opened = true
                    } else if (c == '}') {
                        depth--
                    }
                }
                if (opened && depth <= 0) return index + 1
                index++
            }
            return null
        }
        val indent = indentOf(lines[start - 1])
        var last = start
        for (index in start until lines.size) {
            if (lines[index].isBlank()) continue
            if (indentOf(lines[index]) <= indent) break
            last = index + 1
        }
        return last
    }

    /** Bildirimin imza satırları: gövdeyi açan satıra kadar. */
    private fun signatureEnd(lines: List<String>, start: Int): Int {
        for (index in (start - 1) until minOf(lines.size, start + 5)) {
            if (BODY_OPENER.containsMatchIn(lines[index]) || lines[index].contains("=>")) return index + 1
        }
        return start
    }

    /**
     * `[start, end]` aralığını içeren fonksiyon/metodu gösteren aralıklar (1 tabanlı, kapalı): kısa ise bloğun tamamı,
     * uzunsa bildirimin imzası ve özgün pencere.
     */
    fun enclosingRanges(lines: List<String>, start: Int, end: Int): List<IntRange> {
        val window = lines.subList(start - 1, minOf(end, lines.size)).filter { it.isNotBlank() }
        if (window.isEmpty()) return listOf(start..end)
        val anchorIndent = window.minOf { indentOf(it) }
        var index = start - 1
        while (index >= 1 && index >= start - MAX_DECLARATION_SCAN) {
            val line = lines[index - 1]
            if (line.isBlank() || indentOf(line) >= anchorIndent || !isDeclaration(line)) {
                index--
                continue
            }
            // Hemen üstteki anotasyonlar/dekoratörler bildirime aittir.
            var declarationStart = index
            while (declarationStart > 1 && ANNOTATION.containsMatchIn(lines[declarationStart - 2])) declarationStart--
            val last = blockEnd(lines, index)
            // Bloğu değişiklikten önce kapanan bildirim onu çevrelemez.
            if (last != null && last < start) return listOf(start..end)
            if (last != null && last - declarationStart + 1 <= MAX_ENCLOSING_LINES) {
                return listOf(minOf(declarationStart, start)..maxOf(last, end))
            }
            return listOf(declarationStart..signatureEnd(lines, index), start..end)
        }
        return listOf(start..end)
    }

    private fun mergeRanges(ranges: List<IntRange>): List<IntRange> {
        val merged = mutableListOf<IntRange>()
        for (range in ranges.sortedBy { it.first }) {
            val last = merged.lastOrNull()
            if (last != null && range.first <= last.last + 1) merged[merged.size - 1] = last.first..maxOf(last.last, range.last)
            else merged.add(range)
        }
        return merged
    }

    /**
     * @param readFile depo yoluna göre dosya içeriği; yoksa null. Hata bağlamı atlar, incelemeyi durdurmaz.
     * @param enclosingBlocks pencereyi çevreleyen fonksiyon/metodun tamamına genişletir.
     */
    fun collect(
        diff: String,
        contextLines: Int,
        enclosingBlocks: Boolean = true,
        maxFiles: Int = DEFAULT_MAX_FILES,
        maxFileChars: Int = DEFAULT_MAX_FILE_CHARS,
        readFile: (String) -> String?,
    ): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        if (contextLines <= 0) return result
        for ((file, changes) in changedWindows(diff, contextLines).entries.take(maxFiles)) {
            val content = try {
                readFile(file)
            } catch (e: Throwable) {
                e.rethrowIfControlFlow()
                // Bağlam en iyi çaba: diff tek başına da incelenebilir.
                null
            } ?: continue
            if (content.length > maxFileChars || content.contains('\u0000')) continue
            val lines = content.split(LINE_SPLIT)
            val width = lines.size.toString().length
            val ranges = if (!enclosingBlocks) changes.windows else mergeRanges(
                changes.windows + changes.runs.filter { it.first <= lines.size }
                    .flatMap { enclosingRanges(lines, it.first, minOf(it.last, lines.size)) },
            )
            val sections = ranges
                .map { it.first..minOf(it.last, lines.size) }
                .filter { it.first <= it.last }
                .map { range ->
                    range.joinToString("\n") { number -> "${number.toString().padStart(width)} | ${lines[number - 1]}" }
                }
            if (sections.isNotEmpty()) result[file] = sections.joinToString("\n...\n")
        }
        return result
    }

    /** Bir parçanın dosyaları için bağlam; istemi sınırlı tutmak için karakter bütçesiyle kesilir. */
    fun format(context: Map<String, String>, files: List<String>, maxChars: Int): String {
        val parts = mutableListOf<String>()
        var used = 0
        for (file in files) {
            val text = context[file] ?: continue
            val part = "### $file\n$text\n"
            if (used + part.length > maxChars) break
            parts.add(part)
            used += part.length
        }
        return parts.joinToString("\n")
    }
}
