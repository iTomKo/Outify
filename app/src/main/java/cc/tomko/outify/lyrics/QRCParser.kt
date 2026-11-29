package cc.tomko.outify.lyrics

/**
 * Parser for the QQ provider's QRC XML envelope.
 *
 * The timed lyrics live in the `LyricContent` attribute of `<Lyric_1>`. Each
 * line is `[startMs,durationMs]` followed by `text(absoluteStartMs,durationMs)`
 * pairs; the space before a word belongs to the word before it.
 */
object QRCParser {
    private val lyricContentRegex = Regex("""LyricContent\s*=\s*(?:"([^"]*)"|'([^']*)')""")
    private val headerTagRegex = Regex("""^\[([A-Za-z]+):([^\]]*)\]$""")
    private val lineHeaderRegex = Regex("""^\[(\d+),(\d+)\]""")
    private val wordTokenRegex = Regex("""\((\d+),(\d+)\)""")
    private val numericEntityRegex = Regex("""&#(x[0-9a-fA-F]+|\d+);""")

    private val creditLabels = listOf(
        "lyrics by", "lyrics", "lyric by", "written by", "composed by",
        "arranged by", "produced by", "producer", "作词", "填词", "作曲",
        "编曲", "制作人", "监制", "混音",
    )

    fun parse(
        qrc: String,
        title: String? = null,
        artist: String? = null,
        songDurationMs: Long? = null,
    ): Lyrics {
        val body = decodeEntities(extractContent(qrc))
        val rawLines = parseRawLines(body)

        val sorted = rawLines.sortedBy { it.startMs }
        resolveZeroDurations(sorted, songDurationMs)

        val output = mutableListOf<LyricLine>()
        var currentAgent: String? = null

        sorted.forEachIndexed { index, line ->
            var segments = line.segments.toMutableList()
            var agent = currentAgent

            val fullText = segments.joinToString("") { it.text }
            val colonIndex = fullText.indexOfFirst { it == ':' || it == '：' }
            if (colonIndex > 0) {
                val prefix = fullText.substring(0, colonIndex).trim()
                if (isCreditLabel(prefix)) return@forEachIndexed
                if (isSingerPrefix(prefix, artist)) {
                    agent = prefix
                    currentAgent = prefix
                    segments = dropLeadingChars(segments, colonIndex + 1).toMutableList()
                }
            }

            val text = segments.joinToString("") { it.text }
            if (text.isBlank()) return@forEachIndexed
            if (index < 3 && isMetadataRepeat(text, title, artist)) return@forEachIndexed
            if (segments.isEmpty()) return@forEachIndexed

            output += LyricLine(
                startMs = line.startMs,
                endMs = segments.maxOfOrNull { it.endMs ?: it.startMs },
                segments = segments,
                agent = agent,
            )
        }

        return Lyrics(
            syncType = LyricsSyncType.WORD_SYNCED,
            lines = output,
            language = null,
            source = LyricsSource.QQ,
        )
    }

    private fun extractContent(qrc: String): String {
        val match = lyricContentRegex.find(qrc) ?: return qrc
        return match.groupValues[1].ifEmpty { match.groupValues[2] }
    }

    private fun decodeEntities(value: String): String {
        var decoded = numericEntityRegex.replace(value) { match ->
            val code = match.groupValues[1]
            val value = if (code.startsWith("x", ignoreCase = true)) {
                code.drop(1).toIntOrNull(16)
            } else {
                code.toIntOrNull()
            }
            value?.takeIf { it in Char.MIN_VALUE.code..Char.MAX_VALUE.code }
                ?.toChar()?.toString() ?: match.value
        }
        decoded = decoded
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
        return decoded.replace("&amp;", "&")
    }

    private fun parseRawLines(body: String): List<RawLine> {
        val lines = mutableListOf<RawLine>()
        var offsetMs = 0L

        body.lineSequence().forEach { raw ->
            val line = raw.trim()
            if (line.isEmpty()) return@forEach

            val headerTag = headerTagRegex.matchEntire(line)
            if (headerTag != null) {
                if (headerTag.groupValues[1].equals("offset", ignoreCase = true)) {
                    offsetMs = headerTag.groupValues[2].toLongOrNull() ?: 0L
                }
                return@forEach
            }

            val header = lineHeaderRegex.find(line) ?: return@forEach
            val startMs = header.groupValues[1].toLong() + offsetMs
            val durationMs = header.groupValues[2].toLong()
            val rest = line.substring(header.range.last + 1)
            val segments = parseWords(rest, offsetMs)

            lines += RawLine(
                startMs = startMs,
                endMs = startMs + durationMs,
                segments = segments,
            )
        }
        return lines
    }

    private fun parseWords(rest: String, offsetMs: Long): MutableList<LyricSegment> {
        val segments = mutableListOf<LyricSegment>()
        var cursor = 0

        wordTokenRegex.findAll(rest).forEach { match ->
            val text = rest.substring(cursor, match.range.first)
            val startMs = match.groupValues[1].toLong() + offsetMs
            val durationMs = match.groupValues[2].toLong()
            if (text.isNotEmpty()) {
                segments += LyricSegment(
                    text = text,
                    startMs = startMs,
                    endMs = startMs + durationMs,
                    type = LyricSegmentType.WORD,
                )
            }
            cursor = match.range.last + 1
        }

        val trailing = rest.substring(cursor)
        if (trailing.isNotBlank()) {
            val startMs = segments.lastOrNull()?.endMs ?: rest.firstWordStart(offsetMs)
            segments += LyricSegment(
                text = trailing,
                startMs = startMs,
                endMs = startMs,
                type = LyricSegmentType.WORD,
            )
        }
        return segments
    }

    private fun String.firstWordStart(offsetMs: Long): Long {
        val match = wordTokenRegex.find(this) ?: return offsetMs
        return match.groupValues[1].toLong() + offsetMs
    }

    private fun resolveZeroDurations(lines: List<RawLine>, songDurationMs: Long?) {
        lines.forEachIndexed { index, line ->
            val fallback = lines.getOrNull(index + 1)?.startMs
                ?: songDurationMs
                ?: line.endMs

            line.segments.forEachIndexed { segmentIndex, segment ->
                if (segment.endMs == null || segment.endMs <= segment.startMs) {
                    val nextWordStart = line.segments.getOrNull(segmentIndex + 1)?.startMs
                    val endMs = listOfNotNull(nextWordStart, fallback)
                        .filter { it >= segment.startMs }
                        .minOrNull()
                        ?: (segment.startMs + 1)
                    line.segments[segmentIndex] = segment.copy(endMs = endMs)
                }
            }
        }
    }

    private fun dropLeadingChars(
        segments: List<LyricSegment>,
        count: Int,
    ): List<LyricSegment> {
        var remaining = count
        val result = mutableListOf<LyricSegment>()
        segments.forEach { segment ->
            if (remaining >= segment.text.length) {
                remaining -= segment.text.length
                return@forEach
            }
            result += segment.copy(text = segment.text.substring(remaining))
            remaining = 0
        }
        return result
    }

    private fun isCreditLabel(prefix: String): Boolean {
        val normalized = normalize(prefix)
        return creditLabels.any { label -> normalized.startsWith(normalize(label)) }
    }

    private fun isSingerPrefix(prefix: String, artist: String?): Boolean {
        if (prefix.isEmpty() || prefix.length > 40) return false
        if (!artist.isNullOrBlank() && normalize(prefix) == normalize(artist)) return true
        return prefix.length <= 24 &&
            prefix.none { it.isDigit() } &&
            prefix.all { it.isLetter() || it.isWhitespace() || it in "-'’·." }
    }

    private fun isMetadataRepeat(text: String, title: String?, artist: String?): Boolean {
        val normalized = normalize(text)
        if (normalized.isEmpty()) return false
        return listOfNotNull(
            title,
            artist,
            title?.let { title -> artist?.let { "$title - $it" } },
            artist?.let { artist -> title?.let { "$artist - $it" } },
        ).map(::normalize).any { it == normalized }
    }

    private fun normalize(value: String): String =
        value.lowercase().filter { it.isLetterOrDigit() }

    private data class RawLine(
        val startMs: Long,
        var endMs: Long,
        val segments: MutableList<LyricSegment>,
    )
}
