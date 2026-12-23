package com.example.document

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.RelativeSizeSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.UnderlineSpan
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.charset.Charset
import java.util.Locale
import java.util.zip.ZipInputStream
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Offline, zero-dependency converter that renders Word / Docs files (`.docx`, `.doc`,
 * `.rtf`, `.txt`, `.md`, `.csv`) into clean, paginated vector PDF files via Android's
 * native [PdfDocument]. Converted PDFs flow straight into the existing [DocumentEngine],
 * monochrome laser preview, page range selector, landscape rotation, and QPDL USB driver.
 */
object OfficeDocumentConverter {

    // A4 points at 72 DPI — scales cleanly onto A4/Letter/Legal/A5 via DocumentEngine
    private const val PAGE_WIDTH_PT = 595
    private const val PAGE_HEIGHT_PT = 842
    private const val MARGIN_X_PT = 46f
    private const val MARGIN_TOP_PT = 48f
    private const val MARGIN_BOTTOM_PT = 48f
    private const val PRINTABLE_WIDTH_PT = PAGE_WIDTH_PT - MARGIN_X_PT * 2f
    private const val MAX_INPUT_BYTES = 25 * 1024 * 1024
    private const val MAX_CACHED_PDFS = 6
    private const val DEFAULT_BODY_SP = 10.5f

    val SUPPORTED_EXTENSIONS = setOf("docx", "doc", "rtf", "txt", "md", "csv")

    val SUPPORTED_MIME_TYPES = arrayOf(
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "application/msword",
        "application/rtf",
        "text/rtf",
        "text/plain",
        "text/markdown",
        "text/csv"
    )

    enum class DocFormat {
        DOCX,
        DOC,
        RTF,
        PLAIN_TEXT
    }

    sealed interface DocBlock {
        data class Paragraph(
            val runs: List<DocRun>,
            val align: DocAlign = DocAlign.LEFT,
            val headingLevel: Int = 0, // 0 = body, 1..4 = heading/title
            val isListItem: Boolean = false,
            val spaceBeforePt: Float = 0f,
            val spaceAfterPt: Float = 5f,
            val monospace: Boolean = false
        ) : DocBlock

        data class Table(
            val rows: List<List<String>>
        ) : DocBlock

        data class ImageBlock(
            val imageBytes: ByteArray,
            val align: DocAlign = DocAlign.CENTER
        ) : DocBlock

        data object PageBreak : DocBlock
    }

    enum class DocAlign { LEFT, CENTER, RIGHT }

    data class DocRun(
        val text: String,
        val bold: Boolean = false,
        val italic: Boolean = false,
        val underline: Boolean = false,
        val strike: Boolean = false,
        val fontSizePt: Float? = null
    )

    data class ConvertedPdfResult(
        val pdfFile: File,
        val pageCount: Int
    )

    fun isSupportedDoc(mimeType: String?, fileName: String): Boolean {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.US)
        if (ext in SUPPORTED_EXTENSIONS) return true
        val mime = mimeType?.lowercase(Locale.US).orEmpty()
        return mime == "application/vnd.openxmlformats-officedocument.wordprocessingml.document" ||
            mime == "application/msword" ||
            mime == "application/rtf" ||
            mime == "text/rtf" ||
            mime == "text/plain" ||
            mime == "text/markdown" ||
            mime == "text/csv"
    }

    fun detectFormat(mimeType: String?, fileName: String, magicHeader: ByteArray): DocFormat {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.US)
        val mime = mimeType?.lowercase(Locale.US).orEmpty()
        return when {
            ext == "docx" || mime.contains("wordprocessingml.document") -> DocFormat.DOCX
            ext == "doc" || mime == "application/msword" -> {
                if (isZipMagic(magicHeader)) DocFormat.DOCX else DocFormat.DOC
            }
            ext == "rtf" || mime.contains("rtf") -> DocFormat.RTF
            isZipMagic(magicHeader) -> DocFormat.DOCX
            isOle2Magic(magicHeader) -> DocFormat.DOC
            isRtfMagic(magicHeader) -> DocFormat.RTF
            else -> DocFormat.PLAIN_TEXT
        }
    }

    /**
     * Reads [uri] and converts it to a cached multi-page PDF file inside [Context.getCacheDir].
     */
    fun convertToPdf(
        context: Context,
        uri: Uri,
        fileName: String,
        mimeType: String?
    ): Result<ConvertedPdfResult> = runCatching {
        val rawBytes = context.contentResolver.openInputStream(uri)?.use { stream ->
            readBoundedBytes(stream, MAX_INPUT_BYTES)
        } ?: throw IllegalStateException("Unable to open document file")

        require(rawBytes.isNotEmpty()) { "Document file is empty" }

        val magic = rawBytes.copyOfRange(0, minOf(8, rawBytes.size))
        val format = detectFormat(mimeType, fileName, magic)
        val isMonospace = fileName.lowercase(Locale.US).endsWith(".csv")

        val blocks = when (format) {
            DocFormat.DOCX -> parseDocxBytes(rawBytes)
            DocFormat.DOC -> parseLegacyDocBytes(rawBytes)
            DocFormat.RTF -> parsePlainTextToBlocks(extractRtfText(rawBytes.toString(Charsets.UTF_8)), monospace = false)
            DocFormat.PLAIN_TEXT -> parsePlainTextToBlocks(decodeTextSmart(rawBytes), monospace = isMonospace)
        }

        val effectiveBlocks = if (blocks.isEmpty()) {
            listOf(
                DocBlock.Paragraph(
                    runs = listOf(DocRun("(No readable text found in $fileName)")),
                    spaceAfterPt = 6f
                )
            )
        } else {
            blocks
        }

        val outDir = File(context.cacheDir, "converted_docs").apply { mkdirs() }
        pruneOldConvertedFiles(outDir)
        val outFile = File(outDir, "doc_${System.currentTimeMillis()}.pdf")
        val pageCount = renderBlocksToPdf(effectiveBlocks, outFile)
        require(pageCount > 0) { "Failed to generate printable pages" }
        ConvertedPdfResult(pdfFile = outFile, pageCount = pageCount)
    }

    // -------------------------------------------------------------------------
    // DOCX (OOXML ZIP) Parser — Pure Kotlin + XmlPullParser (JVM Testable)
    // -------------------------------------------------------------------------

    internal fun parseDocxBytes(docxBytes: ByteArray): List<DocBlock> {
        var documentXml: ByteArray? = null
        var stylesXml: ByteArray? = null
        var relsXml: ByteArray? = null
        val mediaMap = mutableMapOf<String, ByteArray>()

        ZipInputStream(ByteArrayInputStream(docxBytes)).use { zis ->
            var entry = zis.nextEntry
            var totalUnzipped = 0L
            while (entry != null) {
                val entryName = entry.name.replace('\\', '/').trimStart('/')
                if (!entry.isDirectory && !entryName.contains("..")) {
                    when {
                        entryName.equals("word/document.xml", ignoreCase = true) -> {
                            val bytes = readZipEntryBounded(zis, 12 * 1024 * 1024)
                            totalUnzipped += bytes.size
                            documentXml = bytes
                        }
                        entryName.equals("word/styles.xml", ignoreCase = true) -> {
                            val bytes = readZipEntryBounded(zis, 2 * 1024 * 1024)
                            totalUnzipped += bytes.size
                            stylesXml = bytes
                        }
                        entryName.equals("word/_rels/document.xml.rels", ignoreCase = true) -> {
                            val bytes = readZipEntryBounded(zis, 1 * 1024 * 1024)
                            totalUnzipped += bytes.size
                            relsXml = bytes
                        }
                        entryName.startsWith("word/media/", ignoreCase = true) -> {
                            if (totalUnzipped < 20 * 1024 * 1024) {
                                val bytes = readZipEntryBounded(zis, 4 * 1024 * 1024)
                                totalUnzipped += bytes.size
                                mediaMap[entryName.lowercase(Locale.US)] = bytes
                            }
                        }
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }

        val docData = documentXml ?: throw IllegalArgumentException("Invalid DOCX archive: missing word/document.xml")
        val imageRels = relsXml?.let { parseRelationships(it) }.orEmpty()
        val headingStyles = stylesXml?.let { parseHeadingStyles(it) }.orEmpty()

        return parseDocumentXml(docData, headingStyles, imageRels, mediaMap)
    }

    private fun parseRelationships(relsBytes: ByteArray): Map<String, String> {
        val result = mutableMapOf<String, String>()
        runCatching {
            val parser = newPullParser(relsBytes)
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG && localName(parser.name) == "Relationship") {
                    val id = parser.getAttributeValue(null, "Id")
                    val target = parser.getAttributeValue(null, "Target")
                    if (!id.isNullOrBlank() && !target.isNullOrBlank()) {
                        val normalized = if (target.startsWith("/")) {
                            target.trimStart('/')
                        } else if (target.startsWith("word/", ignoreCase = true)) {
                            target
                        } else {
                            "word/$target"
                        }.replace('\\', '/').lowercase(Locale.US)
                        result[id] = normalized
                    }
                }
                event = parser.next()
            }
        }
        return result
    }

    private fun parseHeadingStyles(stylesBytes: ByteArray): Map<String, Int> {
        val headings = mutableMapOf<String, Int>()
        runCatching {
            val parser = newPullParser(stylesBytes)
            var event = parser.eventType
            var currentStyleId: String? = null
            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> {
                        val tag = localName(parser.name)
                        if (tag == "style") {
                            currentStyleId = getAttrByLocalName(parser, "styleId")
                        } else if (tag == "name" && currentStyleId != null) {
                            val valName = getAttrByLocalName(parser, "val")?.lowercase(Locale.US).orEmpty()
                            val level = when {
                                valName == "title" || valName == "heading 1" -> 1
                                valName == "subtitle" || valName == "heading 2" -> 2
                                valName == "heading 3" -> 3
                                valName.startsWith("heading ") -> 4
                                else -> 0
                            }
                            if (level > 0) headings[currentStyleId] = level
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        if (localName(parser.name) == "style") currentStyleId = null
                    }
                }
                event = parser.next()
            }
        }
        return headings
    }

    private fun parseDocumentXml(
        xmlBytes: ByteArray,
        headingStyles: Map<String, Int>,
        imageRels: Map<String, String>,
        mediaMap: Map<String, ByteArray>
    ): List<DocBlock> {
        val blocks = mutableListOf<DocBlock>()
        val parser = newPullParser(xmlBytes)

        var inBody = false
        var inTable = false
        var currentRows = mutableListOf<List<String>>()
        var currentRow = mutableListOf<String>()
        var currentCellBuf = StringBuilder()
        var inTableCell = false

        var inParagraph = false
        var inPPr = false
        var inRPr = false
        var inRun = false
        var inText = false

        var paraAlign = DocAlign.LEFT
        var paraHeadingLevel = 0
        var paraIsListItem = false
        var paraSpaceBefore = 0f
        var paraSpaceAfter = 5f
        val paraRuns = mutableListOf<DocRun>()
        val pendingImages = mutableListOf<ByteArray>()
        var hasExplicitPageBreak = false

        var runBold = false
        var runItalic = false
        var runUnderline = false
        var runStrike = false
        var runSizePt: Float? = null
        val runTextBuf = StringBuilder()

        fun flushRun() {
            if (runTextBuf.isNotEmpty()) {
                val txt = runTextBuf.toString()
                runTextBuf.setLength(0)
                if (inTableCell) {
                    currentCellBuf.append(txt)
                } else if (inParagraph) {
                    paraRuns.add(
                        DocRun(
                            text = txt,
                            bold = runBold,
                            italic = runItalic,
                            underline = runUnderline,
                            strike = runStrike,
                            fontSizePt = runSizePt
                        )
                    )
                }
            }
        }

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    val tag = localName(parser.name)
                    when {
                        tag == "body" -> inBody = true
                        !inBody -> Unit

                        tag == "tbl" && !inTable -> {
                            inTable = true
                            currentRows = mutableListOf()
                        }
                        tag == "tr" && inTable -> {
                            currentRow = mutableListOf()
                        }
                        tag == "tc" && inTable -> {
                            inTableCell = true
                            currentCellBuf = StringBuilder()
                        }

                        tag == "p" -> {
                            inParagraph = true
                            paraAlign = DocAlign.LEFT
                            paraHeadingLevel = 0
                            paraIsListItem = false
                            paraSpaceBefore = 0f
                            paraSpaceAfter = 5f
                            paraRuns.clear()
                            pendingImages.clear()
                            hasExplicitPageBreak = false
                        }

                        tag == "pPr" && inParagraph -> inPPr = true
                        tag == "rPr" -> inRPr = true

                        tag == "jc" && inPPr -> {
                            paraAlign = when (getAttrByLocalName(parser, "val")?.lowercase(Locale.US)) {
                                "center" -> DocAlign.CENTER
                                "right", "end" -> DocAlign.RIGHT
                                else -> DocAlign.LEFT
                            }
                        }

                        tag == "pStyle" && inPPr -> {
                            val styleId = getAttrByLocalName(parser, "val").orEmpty()
                            paraHeadingLevel = headingStyles[styleId] ?: inferHeadingLevelFromId(styleId)
                        }

                        tag == "numPr" && inPPr -> paraIsListItem = true

                        tag == "spacing" && inPPr -> {
                            getAttrByLocalName(parser, "before")?.toFloatOrNull()?.let { twips ->
                                paraSpaceBefore = (twips / 20f).coerceIn(0f, 36f)
                            }
                            getAttrByLocalName(parser, "after")?.toFloatOrNull()?.let { twips ->
                                paraSpaceAfter = (twips / 20f).coerceIn(0f, 30f)
                            }
                        }

                        tag == "r" && inParagraph -> {
                            inRun = true
                            runBold = false
                            runItalic = false
                            runUnderline = false
                            runStrike = false
                            runSizePt = null
                            runTextBuf.setLength(0)
                        }

                        tag == "b" && inRPr && inRun -> {
                            val v = getAttrByLocalName(parser, "val")?.lowercase(Locale.US)
                            runBold = v != "0" && v != "false"
                        }
                        tag == "i" && inRPr && inRun -> {
                            val v = getAttrByLocalName(parser, "val")?.lowercase(Locale.US)
                            runItalic = v != "0" && v != "false"
                        }
                        tag == "u" && inRPr && inRun -> {
                            val v = getAttrByLocalName(parser, "val")?.lowercase(Locale.US)
                            runUnderline = v != "none" && v != "0" && v != "false"
                        }
                        tag == "strike" && inRPr && inRun -> {
                            val v = getAttrByLocalName(parser, "val")?.lowercase(Locale.US)
                            runStrike = v != "0" && v != "false"
                        }
                        tag == "sz" && inRPr && inRun -> {
                            getAttrByLocalName(parser, "val")?.toFloatOrNull()?.let { halfPt ->
                                runSizePt = (halfPt / 2f).coerceIn(7f, 42f)
                            }
                        }

                        tag == "t" && inRun -> inText = true
                        tag == "tab" && inRun -> runTextBuf.append("    ")
                        tag == "br" && inRun -> {
                            val brType = getAttrByLocalName(parser, "type")?.lowercase(Locale.US)
                            if (brType == "page" && !inTableCell) {
                                hasExplicitPageBreak = true
                            } else {
                                runTextBuf.append('\n')
                            }
                        }
                        tag == "cr" && inRun -> runTextBuf.append('\n')

                        (tag == "blip" || tag == "imagedata") && !inTableCell -> {
                            val relId = getAttrByLocalName(parser, "embed")
                                ?: getAttrByLocalName(parser, "id")
                            val targetPath = relId?.let { imageRels[it] }
                            val imgBytes = targetPath?.let { mediaMap[it] }
                            if (imgBytes != null && imgBytes.isNotEmpty()) {
                                pendingImages.add(imgBytes)
                            }
                        }
                    }
                }

                XmlPullParser.TEXT -> {
                    if (inText && inRun) {
                        runTextBuf.append(parser.text.orEmpty())
                    }
                }

                XmlPullParser.END_TAG -> {
                    val tag = localName(parser.name)
                    when {
                        tag == "body" -> inBody = false
                        !inBody -> Unit

                        tag == "t" -> inText = false
                        tag == "rPr" -> inRPr = false
                        tag == "pPr" -> inPPr = false

                        tag == "r" -> {
                            flushRun()
                            inRun = false
                        }

                        tag == "p" -> {
                            if (inTableCell) {
                                if (currentCellBuf.isNotEmpty() && !currentCellBuf.endsWith("\n")) {
                                    currentCellBuf.append('\n')
                                }
                            } else {
                                if (paraRuns.isNotEmpty() || pendingImages.isNotEmpty()) {
                                    if (paraRuns.isNotEmpty()) {
                                        blocks.add(
                                            DocBlock.Paragraph(
                                                runs = paraRuns.toList(),
                                                align = paraAlign,
                                                headingLevel = paraHeadingLevel,
                                                isListItem = paraIsListItem,
                                                spaceBeforePt = paraSpaceBefore,
                                                spaceAfterPt = paraSpaceAfter
                                            )
                                        )
                                    }
                                    for (img in pendingImages) {
                                        blocks.add(DocBlock.ImageBlock(img, paraAlign))
                                    }
                                } else {
                                    blocks.add(
                                        DocBlock.Paragraph(
                                            runs = listOf(DocRun(" ")),
                                            spaceAfterPt = 4f
                                        )
                                    )
                                }
                                if (hasExplicitPageBreak) {
                                    blocks.add(DocBlock.PageBreak)
                                }
                            }
                            inParagraph = false
                        }

                        tag == "tc" && inTableCell -> {
                            currentRow.add(currentCellBuf.toString().trim())
                            inTableCell = false
                        }

                        tag == "tr" && inTable -> {
                            if (currentRow.isNotEmpty()) {
                                currentRows.add(currentRow.toList())
                            }
                        }

                        tag == "tbl" && inTable -> {
                            if (currentRows.isNotEmpty()) {
                                blocks.add(DocBlock.Table(currentRows.toList()))
                            }
                            inTable = false
                        }
                    }
                }
            }
            event = parser.next()
        }

        return blocks
    }

    private fun inferHeadingLevelFromId(styleId: String): Int {
        val lower = styleId.lowercase(Locale.US)
        return when {
            lower == "title" || lower == "heading1" || lower == "h1" -> 1
            lower == "subtitle" || lower == "heading2" || lower == "h2" -> 2
            lower == "heading3" || lower == "h3" -> 3
            lower.startsWith("heading") -> 4
            else -> 0
        }
    }

    // -------------------------------------------------------------------------
    // Legacy .DOC, RTF, and Plain Text Fallbacks (Pure Kotlin)
    // -------------------------------------------------------------------------

    internal fun parseLegacyDocBytes(rawBytes: ByteArray): List<DocBlock> {
        val extracted = extractReadableLegacyDocText(rawBytes)
        return parsePlainTextToBlocks(extracted, monospace = false)
    }

    private fun extractReadableLegacyDocText(data: ByteArray): String {
        // Best-effort extraction for Word 97–2003 OLE2 binary documents:
        // collect printable UTF-16LE and ASCII text runs of meaningful length.
        val candidates = mutableListOf<String>()

        // Pass 1: ASCII / Windows-1252 printable runs
        val asciiBuf = StringBuilder()
        for (b in data) {
            val v = b.toInt() and 0xFF
            if (v == 13 || v == 10) {
                asciiBuf.append('\n')
            } else if (v == 9 || v in 32..126) {
                asciiBuf.append(v.toChar())
            } else {
                if (asciiBuf.length >= 24 && isMostlyReadable(asciiBuf)) {
                    candidates.add(asciiBuf.toString().trim())
                }
                asciiBuf.setLength(0)
            }
        }
        if (asciiBuf.length >= 24 && isMostlyReadable(asciiBuf)) {
            candidates.add(asciiBuf.toString().trim())
        }

        // Pass 2: UTF-16LE printable runs (common for Unicode Word 97-2003 docs)
        val utf16Buf = StringBuilder()
        var i = 0
        while (i + 1 < data.size) {
            val lo = data[i].toInt() and 0xFF
            val hi = data[i + 1].toInt() and 0xFF
            val code = (hi shl 8) or lo
            if (code == 13 || code == 10) {
                utf16Buf.append('\n')
            } else if (code == 9 || (hi == 0 && lo in 32..126) || (code in 0x00A0..0x024F)) {
                utf16Buf.append(code.toChar())
            } else {
                if (utf16Buf.length >= 20 && isMostlyReadable(utf16Buf)) {
                    candidates.add(utf16Buf.toString().trim())
                }
                utf16Buf.setLength(0)
            }
            i += 2
        }
        if (utf16Buf.length >= 20 && isMostlyReadable(utf16Buf)) {
            candidates.add(utf16Buf.toString().trim())
        }

        // Filter obvious OLE metadata / Word XML header strings
        val cleaned = candidates.filterNot { line ->
            line.contains("Microsoft Office Word", ignoreCase = true) ||
                line.contains("Normal.dot", ignoreCase = true) ||
                line.contains("Times New Roman", ignoreCase = true) ||
                line.contains("Root Entry", ignoreCase = true) ||
                line.contains("WordDocument", ignoreCase = true) ||
                line.contains("1Table", ignoreCase = true) ||
                line.startsWith("<?xml")
        }

        return (if (cleaned.isNotEmpty()) cleaned else candidates)
            .distinct()
            .joinToString("\n\n")
            .replace("\r\n", "\n")
            .replace('\r', '\n')
    }

    private fun isMostlyReadable(sb: CharSequence): Boolean {
        var letters = 0
        var total = 0
        for (idx in 0 until sb.length) {
            val ch = sb[idx]
            if (!ch.isWhitespace()) {
                total++
                if (ch.isLetterOrDigit() || ch in ".,;:!?()'\"-/&%$@") letters++
            }
        }
        return total >= 12 && (letters.toFloat() / total.toFloat()) >= 0.78f
    }

    internal fun extractRtfText(rtf: String): String {
        val out = StringBuilder(rtf.length / 2)
        val skipStack = ArrayDeque<Boolean>()
        var skipping = false
        var i = 0
        while (i < rtf.length) {
            val ch = rtf[i]
            when (ch) {
                '{' -> {
                    skipStack.addLast(skipping)
                    if (rtf.startsWith("{\\fonttbl", i) ||
                        rtf.startsWith("{\\colortbl", i) ||
                        rtf.startsWith("{\\stylesheet", i) ||
                        rtf.startsWith("{\\info", i) ||
                        rtf.startsWith("{\\*", i)
                    ) {
                        skipping = true
                    }
                    i++
                }
                '}' -> {
                    skipping = if (skipStack.isNotEmpty()) skipStack.removeLast() else false
                    i++
                }
                '\\' -> {
                    i++
                    if (i >= rtf.length) break
                    val next = rtf[i]
                    if (next == '\\' || next == '{' || next == '}') {
                        if (!skipping) out.append(next)
                        i++
                    } else if (next == '\'') {
                        if (i + 2 < rtf.length) {
                            val byteVal = rtf.substring(i + 1, i + 3).toIntOrNull(16)
                            if (byteVal != null && !skipping) out.append(byteVal.toChar())
                            i += 3
                        } else {
                            i++
                        }
                    } else if (next == '\n' || next == '\r') {
                        if (!skipping) out.append('\n')
                        i++
                    } else {
                        val wordStart = i
                        while (i < rtf.length && rtf[i].isLetter()) i++
                        val word = rtf.substring(wordStart, i)
                        if (i < rtf.length && (rtf[i] == '-' || rtf[i].isDigit())) {
                            if (rtf[i] == '-') i++
                            while (i < rtf.length && rtf[i].isDigit()) i++
                        }
                        if (i < rtf.length && rtf[i] == ' ') i++
                        if (!skipping) {
                            when (word) {
                                "par", "line" -> out.append('\n')
                                "tab" -> out.append("    ")
                            }
                        }
                    }
                }
                '\r', '\n' -> i++
                else -> {
                    if (!skipping) out.append(ch)
                    i++
                }
            }
        }
        return out.toString().trim()
    }

    internal fun parsePlainTextToBlocks(text: String, monospace: Boolean): List<DocBlock> {
        val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
        return normalized.split('\n').map { line ->
            DocBlock.Paragraph(
                runs = listOf(DocRun(line.ifEmpty { " " })),
                spaceAfterPt = if (line.isBlank()) 4f else 3f,
                monospace = monospace
            )
        }
    }

    // -------------------------------------------------------------------------
    // Native Android PdfDocument Paginator
    // -------------------------------------------------------------------------

    private fun renderBlocksToPdf(blocks: List<DocBlock>, outFile: File): Int {
        val pdfDoc = PdfDocument()
        var pageNumber = 1
        var page = pdfDoc.startPage(PdfDocument.PageInfo.Builder(PAGE_WIDTH_PT, PAGE_HEIGHT_PT, pageNumber).create())
        var canvas = page.canvas
        canvas.drawColor(Color.WHITE)
        var cursorY = MARGIN_TOP_PT

        fun startNewPage() {
            pdfDoc.finishPage(page)
            pageNumber++
            page = pdfDoc.startPage(PdfDocument.PageInfo.Builder(PAGE_WIDTH_PT, PAGE_HEIGHT_PT, pageNumber).create())
            canvas = page.canvas
            canvas.drawColor(Color.WHITE)
            cursorY = MARGIN_TOP_PT
        }

        val maxBottom = PAGE_HEIGHT_PT - MARGIN_BOTTOM_PT

        val bodyPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = DEFAULT_BODY_SP
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        }
        val monoPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 8.5f
            typeface = Typeface.MONOSPACE
        }
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            style = Paint.Style.STROKE
            strokeWidth = 0.7f
        }
        val headerBgPaint = Paint().apply {
            color = Color.rgb(236, 236, 236)
            style = Paint.Style.FILL
        }

        try {
            for (block in blocks) {
                when (block) {
                    DocBlock.PageBreak -> {
                        if (cursorY > MARGIN_TOP_PT + 1f) {
                            startNewPage()
                        }
                    }

                    is DocBlock.Paragraph -> {
                        val paint = if (block.monospace) monoPaint else bodyPaint
                        val indentPt = if (block.isListItem) 16f else 0f
                        val availableWidth = (PRINTABLE_WIDTH_PT - indentPt).roundToInt().coerceAtLeast(100)
                        val spanned = buildSpannedText(block)
                        val alignment = when (block.align) {
                            DocAlign.CENTER -> Layout.Alignment.ALIGN_CENTER
                            DocAlign.RIGHT -> Layout.Alignment.ALIGN_OPPOSITE
                            DocAlign.LEFT -> Layout.Alignment.ALIGN_NORMAL
                        }
                        val layout = StaticLayout.Builder
                            .obtain(spanned, 0, spanned.length, paint, availableWidth)
                            .setAlignment(alignment)
                            .setLineSpacing(2.2f, 1.12f)
                            .setIncludePad(false)
                            .build()

                        if (cursorY > MARGIN_TOP_PT && cursorY + block.spaceBeforePt + layout.height > maxBottom) {
                            startNewPage()
                        } else {
                            cursorY += block.spaceBeforePt
                        }

                        var drawnLine = 0
                        while (drawnLine < layout.lineCount) {
                            val startTop = layout.getLineTop(drawnLine)
                            var endLine = drawnLine
                            while (endLine < layout.lineCount) {
                                val sliceHeight = layout.getLineBottom(endLine) - startTop
                                if (cursorY + sliceHeight > maxBottom && endLine > drawnLine) break
                                if (cursorY + sliceHeight > maxBottom && cursorY > MARGIN_TOP_PT + 1f) break
                                endLine++
                            }
                            if (endLine == drawnLine) {
                                startNewPage()
                                continue
                            }
                            val sliceBottom = layout.getLineBottom(endLine - 1)
                            val sliceHeight = (sliceBottom - startTop).toFloat()

                            canvas.save()
                            canvas.translate(MARGIN_X_PT + indentPt, cursorY - startTop)
                            canvas.clipRect(0f, startTop.toFloat(), availableWidth.toFloat(), sliceBottom.toFloat())
                            layout.draw(canvas)
                            canvas.restore()

                            cursorY += sliceHeight
                            drawnLine = endLine
                            if (drawnLine < layout.lineCount) {
                                startNewPage()
                            }
                        }
                        cursorY += block.spaceAfterPt
                    }

                    is DocBlock.ImageBlock -> {
                        val bmp = decodeEmbeddedImage(block.imageBytes)
                        if (bmp != null) {
                            try {
                                val maxImgH = (maxBottom - MARGIN_TOP_PT) * 0.85f
                                val scale = min(
                                    PRINTABLE_WIDTH_PT / bmp.width.toFloat().coerceAtLeast(1f),
                                    maxImgH / bmp.height.toFloat().coerceAtLeast(1f)
                                ).coerceAtMost(1f)
                                val drawW = bmp.width * scale
                                val drawH = bmp.height * scale
                                if (cursorY > MARGIN_TOP_PT + 1f && cursorY + drawH > maxBottom) {
                                    startNewPage()
                                }
                                val drawX = when (block.align) {
                                    DocAlign.LEFT -> MARGIN_X_PT
                                    DocAlign.RIGHT -> PAGE_WIDTH_PT - MARGIN_X_PT - drawW
                                    DocAlign.CENTER -> MARGIN_X_PT + (PRINTABLE_WIDTH_PT - drawW) / 2f
                                }
                                canvas.drawBitmap(bmp, null, RectF(drawX, cursorY, drawX + drawW, cursorY + drawH), null)
                                cursorY += drawH + 8f
                            } finally {
                                bmp.recycle()
                            }
                        }
                    }

                    is DocBlock.Table -> {
                        val maxCols = block.rows.maxOfOrNull { it.size } ?: continue
                        if (maxCols <= 0) continue
                        val colW = PRINTABLE_WIDTH_PT / maxCols
                        val cellPadX = 5f
                        val cellPadY = 4f
                        val cellTextW = (colW - cellPadX * 2f).roundToInt().coerceAtLeast(24)

                        val tableBodyPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                            color = Color.BLACK
                            textSize = 9f
                            typeface = Typeface.SANS_SERIF
                        }
                        val tableHeaderPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                            color = Color.BLACK
                            textSize = 9f
                            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                        }

                        for ((rowIdx, row) in block.rows.withIndex()) {
                            val isHeader = rowIdx == 0 && block.rows.size > 1
                            val cellPaint = if (isHeader) tableHeaderPaint else tableBodyPaint
                            val cellLayouts = (0 until maxCols).map { colIdx ->
                                val cellText = row.getOrNull(colIdx).orEmpty()
                                StaticLayout.Builder
                                    .obtain(cellText, 0, cellText.length, cellPaint, cellTextW)
                                    .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                                    .setIncludePad(false)
                                    .build()
                            }
                            val rowH = (cellLayouts.maxOfOrNull { it.height } ?: 12) + cellPadY * 2f
                            if (cursorY > MARGIN_TOP_PT + 1f && cursorY + rowH > maxBottom) {
                                startNewPage()
                            }
                            var x = MARGIN_X_PT
                            for (colIdx in 0 until maxCols) {
                                val cellRect = RectF(x, cursorY, x + colW, cursorY + rowH)
                                if (isHeader) canvas.drawRect(cellRect, headerBgPaint)
                                canvas.drawRect(cellRect, borderPaint)
                                canvas.save()
                                canvas.translate(x + cellPadX, cursorY + cellPadY)
                                cellLayouts[colIdx].draw(canvas)
                                canvas.restore()
                                x += colW
                            }
                            cursorY += rowH
                        }
                        cursorY += 8f
                    }
                }
            }

            pdfDoc.finishPage(page)
            FileOutputStream(outFile).use { fos ->
                pdfDoc.writeTo(fos)
                fos.flush()
            }
            return pageNumber
        } finally {
            pdfDoc.close()
        }
    }

    private fun buildSpannedText(block: DocBlock.Paragraph): SpannableStringBuilder {
        val sb = SpannableStringBuilder()
        if (block.isListItem) {
            sb.append("• ")
        }
        val headingScale = when (block.headingLevel) {
            1 -> 1.6f
            2 -> 1.32f
            3 -> 1.15f
            4 -> 1.05f
            else -> 1f
        }
        for (run in block.runs) {
            val start = sb.length
            sb.append(run.text)
            val end = sb.length
            if (end <= start) continue

            val bold = run.bold || block.headingLevel in 1..3
            if (bold && run.italic) {
                sb.setSpan(StyleSpan(Typeface.BOLD_ITALIC), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            } else if (bold) {
                sb.setSpan(StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            } else if (run.italic) {
                sb.setSpan(StyleSpan(Typeface.ITALIC), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (run.underline) {
                sb.setSpan(UnderlineSpan(), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (run.strike) {
                sb.setSpan(StrikethroughSpan(), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            val sizeRatio = if (run.fontSizePt != null) {
                run.fontSizePt / DEFAULT_BODY_SP
            } else {
                headingScale
            }
            if (kotlin.math.abs(sizeRatio - 1f) > 0.04f) {
                sb.setSpan(RelativeSizeSpan(sizeRatio), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        if (sb.isEmpty()) sb.append(" ")
        return sb
    }

    private fun decodeEmbeddedImage(bytes: ByteArray): Bitmap? {
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            while (bounds.outWidth / sample > 1400 || bounds.outHeight / sample > 1400) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        }.getOrNull()
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun newPullParser(xmlBytes: ByteArray): XmlPullParser {
        val factory = XmlPullParserFactory.newInstance().apply {
            isNamespaceAware = false
        }
        return factory.newPullParser().apply {
            setInput(ByteArrayInputStream(xmlBytes), "UTF-8")
        }
    }

    private fun localName(raw: String?): String {
        if (raw == null) return ""
        val idx = raw.indexOf(':')
        return if (idx >= 0) raw.substring(idx + 1) else raw
    }

    private fun getAttrByLocalName(parser: XmlPullParser, targetLocal: String): String? {
        for (i in 0 until parser.attributeCount) {
            if (localName(parser.getAttributeName(i)) == targetLocal) {
                return parser.getAttributeValue(i)
            }
        }
        return null
    }

    private fun decodeTextSmart(bytes: ByteArray): String {
        return when {
            bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() ->
                String(bytes, 2, bytes.size - 2, Charset.forName("UTF-16LE"))
            bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte() ->
                String(bytes, 2, bytes.size - 2, Charset.forName("UTF-16BE"))
            bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte() ->
                String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
            else -> String(bytes, Charsets.UTF_8)
        }
    }

    private fun readBoundedBytes(input: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (total < maxBytes) {
            val n = input.read(buf, 0, minOf(buf.size, maxBytes - total))
            if (n <= 0) break
            out.write(buf, 0, n)
            total += n
        }
        return out.toByteArray()
    }

    private fun readZipEntryBounded(zis: ZipInputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (total < maxBytes) {
            val n = zis.read(buf, 0, minOf(buf.size, maxBytes - total))
            if (n <= 0) break
            out.write(buf, 0, n)
            total += n
        }
        return out.toByteArray()
    }

    private fun pruneOldConvertedFiles(dir: File) {
        val files = dir.listFiles()?.sortedByDescending { it.lastModified() }.orEmpty()
        if (files.size >= MAX_CACHED_PDFS) {
            files.drop(MAX_CACHED_PDFS - 1).forEach { runCatching { it.delete() } }
        }
    }

    private fun isZipMagic(header: ByteArray): Boolean {
        return header.size >= 4 &&
            header[0] == 'P'.code.toByte() &&
            header[1] == 'K'.code.toByte() &&
            (header[2].toInt() == 0x03 || header[2].toInt() == 0x05) &&
            (header[3].toInt() == 0x04 || header[3].toInt() == 0x06)
    }

    private fun isOle2Magic(header: ByteArray): Boolean {
        return header.size >= 8 &&
            (header[0].toInt() and 0xFF) == 0xD0 &&
            (header[1].toInt() and 0xFF) == 0xCF &&
            (header[2].toInt() and 0xFF) == 0x11 &&
            (header[3].toInt() and 0xFF) == 0xE0
    }

    private fun isRtfMagic(header: ByteArray): Boolean {
        return header.size >= 5 &&
            header[0] == '{'.code.toByte() &&
            header[1] == '\\'.code.toByte() &&
            header[2] == 'r'.code.toByte() &&
            header[3] == 't'.code.toByte() &&
            header[4] == 'f'.code.toByte()
    }
}
