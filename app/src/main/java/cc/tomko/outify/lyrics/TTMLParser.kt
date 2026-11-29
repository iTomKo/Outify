package cc.tomko.outify.lyrics

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader

data class TTMLLyrics(
    val lines: List<TTMLLine>,
    val language: String?,
)

data class TTMLLine(
    val startMs: Long,
    val endMs: Long,
    val syllables: List<TTMLSyllable>,
    val agent: String? = null,
)

data class TTMLSyllable(
    val text: String,
    val startMs: Long,
    val endMs: Long,
    val isBackground: Boolean = false,
)

/** Maps the debug-friendly TTML model onto the shared provider model. */
fun TTMLLyrics.toLyrics(): Lyrics {
    val lines = lines.map { line ->
        LyricLine(
            startMs = line.startMs,
            endMs = line.endMs,
            segments = line.syllables.map { syllable ->
                LyricSegment(
                    text = syllable.text,
                    startMs = syllable.startMs,
                    endMs = syllable.endMs,
                    type = LyricSegmentType.SYLLABLE,
                    isBackground = syllable.isBackground,
                )
            },
            agent = line.agent,
        )
    }
    val syncType = if (lines.any { it.segments.size > 1 }) {
        LyricsSyncType.SYLLABLE_SYNCED
    } else {
        LyricsSyncType.LINE_SYNCED
    }
    return Lyrics(
        syncType = syncType,
        lines = lines,
        language = language,
        source = LyricsSource.TTML,
    )
}

object TTMLParser {
    private const val TTM_NS =
        "http://www.w3.org/ns/ttml#metadata"
    private const val XML_NS =
        "http://www.w3.org/XML/1998/namespace"

    fun parse(ttml: String): TTMLLyrics {
        val parser = Xml.newPullParser();
        parser.setInput(StringReader(ttml))

        val lines = mutableListOf<TTMLLine>()
        var language: String? = null

        var event = parser.eventType

        while (event != XmlPullParser.END_DOCUMENT) {
            if(event == XmlPullParser.START_TAG) {
                when (parser.name) {
                    "tt" -> {
                        language = parser.getAttributeValue(
                            XML_NS, "lang"
                        )
                    }

                    "p" -> {
                        parseLine(parser)?.let(lines::add)
                    }
                }
            }

            event = parser.next()
        }

        return TTMLLyrics(
            lines = lines,
            language = language,
        )
    }


    private fun parseLine(parser: XmlPullParser): TTMLLine? {
        val startMs = parser.getAttributeValue(null, "begin")
            ?.let(::parseTime) ?: return skipLine(parser)

        val endMs = parser.getAttributeValue(null, "end")
            ?.let(::parseTime) ?: return skipLine(parser)

        val agent = parser.getAttributeValue(TTM_NS, "agent")
        val syllables = mutableListOf<TTMLSyllable>()

        parseChildren(parser, "p", false, syllables)

        return TTMLLine(startMs, endMs, syllables, agent)
    }

    private fun parseChildren(
        parser: XmlPullParser,
        endTag: String,
        background: Boolean,
        output: MutableList<TTMLSyllable>
    ) {
        while (true) {
            when (parser.nextToken()) {
                XmlPullParser.START_TAG -> {
                    if (parser.name == "span") {
                        parseSpan(parser, background, output)
                    } else {
                        skipElement(parser)
                    }
                }

                XmlPullParser.TEXT,
                XmlPullParser.CDSECT,
                XmlPullParser.IGNORABLE_WHITESPACE -> {
                    if (output.isNotEmpty()) {
                        val last = output.last()
                        output[output.lastIndex] = last.copy(
                            text = last.text + parser.text
                        )
                    }
                }

                XmlPullParser.END_TAG -> {
                    if (parser.name == endTag) return
                }

                XmlPullParser.END_DOCUMENT -> return
            }
        }
    }

    private fun parseSpan(
        parser: XmlPullParser,
        inheritedBackground: Boolean,
        output: MutableList<TTMLSyllable>
    ) {
        val isBackground = inheritedBackground ||
                parser.getAttributeValue(TTM_NS, "role") == "x-bg"

        val begin = parser.getAttributeValue(null, "begin")
            ?.let(::parseTime)

        val end = parser.getAttributeValue(null, "end")
            ?.let(::parseTime)

        if (begin != null && end != null && end >= begin) {
            val text = StringBuilder()
            var depth = 1

            while (depth > 0) {
                when (parser.nextToken()) {
                    XmlPullParser.START_TAG -> depth++
                    XmlPullParser.END_TAG -> depth--
                    XmlPullParser.TEXT,
                    XmlPullParser.CDSECT,
                    XmlPullParser.IGNORABLE_WHITESPACE ->
                        text.append(parser.text)
                }
            }

            output.add(
                TTMLSyllable(
                    text = text.toString(),
                    startMs = begin,
                    endMs = end,
                    isBackground = isBackground
                )
            )
        } else {
            parseChildren(parser, "span", isBackground, output)
        }
    }

    private fun parseTime(value: String): Long? {
        return try {
            val parts = value.split(":")
            val seconds = when (parts.size) {
                3 -> parts[0].toLong() * 3600 +
                        parts[1].toLong() * 60 +
                        parts[2].toDouble()

                2 -> parts[0].toLong() * 60 +
                        parts[1].toDouble()

                1 -> parts[0].toDouble()

                else -> return null
            }

            (seconds * 1000).toLong()
        } catch (_: NumberFormatException) {
            null
        }
    }

    private fun skipLine(parser: XmlPullParser): TTMLLine? {
        skipElement(parser)
        return null
    }

    private fun skipElement(parser: XmlPullParser) {
        var depth = 1

        while (depth > 0) {
            when (parser.next()) {
                XmlPullParser.START_TAG -> depth++
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> return
            }
        }
    }
}