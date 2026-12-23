package com.example.network

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.example.data.PrintHistoryRepository
import com.example.data.PrintJobRecord
import com.example.data.PrintJobSource
import com.example.data.PrintJobStatus
import com.example.data.PrinterPreferencesRepository
import com.example.document.DocumentEngine
import com.example.document.MonochromeProcessor
import com.example.model.DitherMode
import com.example.model.DocumentType
import com.example.model.PaperSize
import com.example.model.PhotoLayoutGeometry
import com.example.model.PhotoLayoutOptions
import com.example.model.PrintOrientation
import com.example.model.PrintSettings
import com.example.model.ScaleMode
import com.example.model.UsbPrinterStatus
import com.example.printer.Algo0x11Encoder
import com.example.printer.SplQpdlEncoder
import com.example.printer.UsbPrinterManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import kotlin.math.roundToInt

/**
 * Reuses the existing [DocumentEngine], [MonochromeProcessor], [SplQpdlEncoder], and
 * [UsbPrinterManager] pipeline for incoming Wi-Fi IPP network print jobs, and logs
 * every job to the shared Room [PrintHistoryRepository].
 */
class NetworkPrintPipeline(
    private val context: Context,
    private val usbPrinterManager: UsbPrinterManager,
    private val prefsRepository: PrinterPreferencesRepository,
    private val historyRepository: PrintHistoryRepository,
    private val printerUuidProvider: () -> String,
    private val boundPortProvider: () -> Int,
    private val onJobActivityChanged: (activeJobTitle: String?, clientIp: String?) -> Unit
) : IppPrintPipeline {

    private val appContext = context.applicationContext

    override fun currentPrinterSnapshot(): IppPrinterSnapshot {
        val usb = usbPrinterManager.status.value
        val ip = AlwaysReadyServerState.resolveLocalIpv4Address() ?: "127.0.0.1"
        val port = boundPortProvider().takeIf { it > 0 } ?: EmbeddedIppServer.FALLBACK_IPP_PORT
        val printerUri = "ipp://$ip:$port/ipp/print"

        val defaultModel = "Samsung SCX-3200"
        return when (usb) {
            is UsbPrinterStatus.Connected -> {
                val model = usb.details.productName.ifBlank { defaultModel }
                val paperEmpty = usb.details.portFlags.paperEmpty
                val hasFault = !usb.details.portFlags.noError
                val state = when {
                    paperEmpty || hasFault -> IppCodec.PRINTER_STATE_STOPPED
                    usb.isBusy -> IppCodec.PRINTER_STATE_PROCESSING
                    else -> IppCodec.PRINTER_STATE_IDLE
                }
                val reasons = buildList {
                    if (paperEmpty) add("media-empty-error")
                    if (hasFault) add("other-error")
                    if (isEmpty()) add("none")
                }
                IppPrinterSnapshot(
                    printerName = model,
                    makeAndModel = "${usb.details.manufacturer} $model".trim(),
                    printerUri = printerUri,
                    printerUuid = printerUuidProvider(),
                    ippPrinterState = state,
                    stateReasons = reasons,
                    acceptingJobs = !paperEmpty && !hasFault
                )
            }

            is UsbPrinterStatus.PermissionRequired -> {
                val model = usb.details.productName.ifBlank { defaultModel }
                IppPrinterSnapshot(
                    printerName = model,
                    makeAndModel = "${usb.details.manufacturer} $model".trim(),
                    printerUri = printerUri,
                    printerUuid = printerUuidProvider(),
                    ippPrinterState = IppCodec.PRINTER_STATE_STOPPED,
                    stateReasons = listOf("connecting-to-device"),
                    acceptingJobs = false
                )
            }

            else -> {
                IppPrinterSnapshot(
                    printerName = defaultModel,
                    makeAndModel = defaultModel,
                    printerUri = printerUri,
                    printerUuid = printerUuidProvider(),
                    ippPrinterState = IppCodec.PRINTER_STATE_STOPPED,
                    stateReasons = listOf("offline-report"),
                    acceptingJobs = false
                )
            }
        }
    }

    override suspend fun executePrintJob(request: IncomingIppPrintRequest): IppPrintExecutionResult =
        withContext(Dispatchers.IO) {
            val startMs = System.currentTimeMillis()
            val defaults = prefsRepository.defaultsFlow.first()
            val settings = PrintSettings(
                copies = request.copies.coerceIn(1, 99),
                paperSize = request.paperSize,
                orientation = PrintOrientation.AUTO,
                scaleMode = ScaleMode.FIT,
                quality = defaults.quality,
                dialect = defaults.dialect
            )

            usbPrinterManager.refreshDevices()
            val usbStatus = usbPrinterManager.status.value
            if (usbStatus !is UsbPrinterStatus.Connected) {
                val reason = when (usbStatus) {
                    is UsbPrinterStatus.PermissionRequired -> "USB permission required on phone"
                    else -> "USB printer disconnected"
                }
                recordNetworkJob(
                    request = request,
                    docType = resolveDocTypeLabel(request.documentFormat),
                    pageCount = 0,
                    settings = settings,
                    bytesSent = 0L,
                    startMs = startMs,
                    status = PrintJobStatus.FAILED,
                    error = reason
                )
                return@withContext IppPrintExecutionResult(success = false, errorReason = reason)
            }

            val detectedFormat = sniffDocumentFormat(request.documentFile, request.documentFormat)
            val docTypeLabel = resolveDocTypeLabel(detectedFormat)
            var pagesPrinted = 0
            var bytesTransferred = 0L

            onJobActivityChanged(request.jobName, request.clientIp)
            try {
                val transferResult = when (detectedFormat) {
                    "application/pdf" -> streamPdfFile(
                        file = request.documentFile,
                        jobTitle = request.jobName,
                        settings = settings,
                        ditherMode = defaults.ditherMode
                    ) { pages -> pagesPrinted = pages }

                    "image/pwg-raster", "image/urf" -> streamPwgRasterFile(
                        file = request.documentFile,
                        jobTitle = request.jobName,
                        settings = settings,
                        ditherMode = defaults.ditherMode
                    ) { pages -> pagesPrinted = pages }

                    "image/jpeg", "image/png" -> streamImageFile(
                        file = request.documentFile,
                        jobTitle = request.jobName,
                        settings = settings,
                        ditherMode = DitherMode.HALFTONE_PHOTO
                    ) { pages -> pagesPrinted = pages }

                    else -> Result.failure(IllegalArgumentException("Unsupported format: $detectedFormat"))
                }

                transferResult.fold(
                    onSuccess = { bytesSent ->
                        bytesTransferred = bytesSent
                        recordNetworkJob(
                            request = request,
                            docType = docTypeLabel,
                            pageCount = pagesPrinted.coerceAtLeast(1),
                            settings = settings,
                            bytesSent = bytesSent,
                            startMs = startMs,
                            status = PrintJobStatus.COMPLETED,
                            error = null
                        )
                        IppPrintExecutionResult(
                            success = true,
                            pagesPrinted = pagesPrinted.coerceAtLeast(1),
                            bytesTransferred = bytesSent
                        )
                    },
                    onFailure = { err ->
                        val msg = err.message ?: "USB transfer failed"
                        recordNetworkJob(
                            request = request,
                            docType = docTypeLabel,
                            pageCount = pagesPrinted,
                            settings = settings,
                            bytesSent = bytesTransferred,
                            startMs = startMs,
                            status = PrintJobStatus.FAILED,
                            error = msg
                        )
                        IppPrintExecutionResult(success = false, errorReason = msg)
                    }
                )
            } catch (_: CancellationException) {
                recordNetworkJob(
                    request = request,
                    docType = docTypeLabel,
                    pageCount = pagesPrinted,
                    settings = settings,
                    bytesSent = bytesTransferred,
                    startMs = startMs,
                    status = PrintJobStatus.CANCELLED,
                    error = "Canceled by IPP client"
                )
                IppPrintExecutionResult(success = false, cancelled = true, errorReason = "Canceled by IPP client")
            } catch (t: Throwable) {
                val msg = t.message ?: "Network print failed"
                recordNetworkJob(
                    request = request,
                    docType = docTypeLabel,
                    pageCount = pagesPrinted,
                    settings = settings,
                    bytesSent = bytesTransferred,
                    startMs = startMs,
                    status = PrintJobStatus.FAILED,
                    error = msg
                )
                IppPrintExecutionResult(success = false, errorReason = msg)
            } finally {
                onJobActivityChanged(null, null)
            }
        }

    private suspend fun streamPdfFile(
        file: File,
        jobTitle: String,
        settings: PrintSettings,
        ditherMode: DitherMode,
        onPageCount: (Int) -> Unit
    ): Result<Long> {
        val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        return pfd.use { descriptor ->
            PdfRenderer(descriptor).use { renderer ->
                val totalPages = renderer.pageCount
                if (totalPages <= 0) {
                    return@use Result.failure(IllegalStateException("Incoming PDF has no pages"))
                }
                onPageCount(totalPages)
                val xDpi = settings.quality.xDpi
                val yDpi = settings.quality.yDpi
                val pjlHeader = SplQpdlEncoder.buildPjlHeader(settings.quality, jobTitle)
                val pjlFooter = SplQpdlEncoder.buildPjlFooter()

                val chunks = sequence {
                    yield(pjlHeader)
                    for (pageIdx in 0 until totalPages) {
                        renderer.openPage(pageIdx).use { page ->
                            val rotateToPortrait = MonochromeProcessor.resolveIsLandscape(
                                orientation = settings.orientation,
                                contentAspectIsLandscape = page.width > page.height
                            )
                            val (pageW, pageH) = MonochromeProcessor.resolvePhysicalPrinterDimensions(
                                paperSize = settings.paperSize,
                                xDpi = xDpi,
                                yDpi = yDpi
                            )
                            val bandBitmap = Bitmap.createBitmap(
                                pageW,
                                SplQpdlEncoder.BAND_HEIGHT_LINES,
                                Bitmap.Config.ARGB_8888
                            )
                            try {
                                val ditherer = MonochromeProcessor.StreamingBandDitherer(
                                    widthPx = pageW,
                                    brightness = 0f,
                                    contrast = 1.0f,
                                    ditherMode = ditherMode
                                )
                                yield(SplQpdlEncoder.buildPageStartHeader(pageW, pageH, settings))
                                var y = 0
                                var bandIndex = 0
                                while (y < pageH) {
                                    val bandH = minOf(SplQpdlEncoder.BAND_HEIGHT_LINES, pageH - y)
                                    DocumentEngine.renderPdfPageBand(
                                        page = page,
                                        bandBitmap = bandBitmap,
                                        pageW = pageW,
                                        pageH = pageH,
                                        bandY = y,
                                        xDpi = xDpi,
                                        yDpi = yDpi,
                                        rotateLandscapeToPortrait = rotateToPortrait
                                    )
                                    val packed = ditherer.ditherBand(bandBitmap, bandH, y)
                                    val widthBytes = (pageW + 7) / 8
                                    if (settings.dialect.compByte != 0x11 ||
                                        !Algo0x11Encoder.isBandEmpty(packed, widthBytes, bandH)
                                    ) {
                                        yield(
                                            SplQpdlEncoder.encodeBandRecord(
                                                bandIndex = bandIndex,
                                                packedBand1bpp = packed,
                                                widthPx = pageW,
                                                bandHeight = bandH,
                                                dialect = settings.dialect,
                                                isLastBand = (y + bandH >= pageH)
                                            )
                                        )
                                    }
                                    y += bandH
                                    bandIndex++
                                }
                                yield(SplQpdlEncoder.buildPageEndFooter(settings.copies))
                            } finally {
                                bandBitmap.recycle()
                            }
                        }
                    }
                    yield(pjlFooter)
                }

                usbPrinterManager.streamPrintJob(
                    chunks = chunks,
                    estimatedTotalBytes = 0L
                ) { _, _ -> }
            }
        }
    }

    private suspend fun streamImageFile(
        file: File,
        jobTitle: String,
        settings: PrintSettings,
        ditherMode: DitherMode,
        onPageCount: (Int) -> Unit
    ): Result<Long> {
        val photo = MonochromeProcessor.loadScaledBitmap(appContext, Uri.fromFile(file), 2048)
            ?: return Result.failure(IllegalStateException("Unable to decode incoming network image"))
        onPageCount(1)
        return try {
            val layout = PhotoLayoutOptions()
            val sheetPlan = PhotoLayoutGeometry.computeSheetPlan(
                paperSize = settings.paperSize,
                orientation = settings.orientation,
                layout = layout,
                primaryPhotoIsLandscape = photo.width > photo.height
            )
            val xDpi = settings.quality.xDpi
            val yDpi = settings.quality.yDpi
            val (pageW, pageH) = MonochromeProcessor.resolvePhysicalPrinterDimensions(
                paperSize = settings.paperSize,
                xDpi = xDpi,
                yDpi = yDpi
            )
            val bandBitmap = Bitmap.createBitmap(
                pageW,
                SplQpdlEncoder.BAND_HEIGHT_LINES,
                Bitmap.Config.ARGB_8888
            )
            try {
                val pjlHeader = SplQpdlEncoder.buildPjlHeader(settings.quality, jobTitle)
                val pjlFooter = SplQpdlEncoder.buildPjlFooter()
                val chunks = sequence {
                    yield(pjlHeader)
                    val ditherer = MonochromeProcessor.StreamingBandDitherer(
                        widthPx = pageW,
                        brightness = 0f,
                        contrast = 1.0f,
                        ditherMode = ditherMode
                    )
                    yield(SplQpdlEncoder.buildPageStartHeader(pageW, pageH, settings))
                    var y = 0
                    var bandIndex = 0
                    while (y < pageH) {
                        val bandH = minOf(SplQpdlEncoder.BAND_HEIGHT_LINES, pageH - y)
                        MonochromeProcessor.drawPhotoSheetBand(
                            photosForSheet = listOf(photo),
                            sheetPlan = sheetPlan,
                            bandBitmap = bandBitmap,
                            pageW = pageW,
                            pageH = pageH,
                            bandY = y,
                            scaleMode = settings.scaleMode,
                            layout = layout,
                            rotateLandscapeToPortrait = sheetPlan.sheetIsLandscape
                        )
                        val packed = ditherer.ditherBand(bandBitmap, bandH, y)
                        val widthBytes = (pageW + 7) / 8
                        if (settings.dialect.compByte != 0x11 ||
                            !Algo0x11Encoder.isBandEmpty(packed, widthBytes, bandH)
                        ) {
                            yield(
                                SplQpdlEncoder.encodeBandRecord(
                                    bandIndex = bandIndex,
                                    packedBand1bpp = packed,
                                    widthPx = pageW,
                                    bandHeight = bandH,
                                    dialect = settings.dialect,
                                    isLastBand = (y + bandH >= pageH)
                                )
                            )
                        }
                        y += bandH
                        bandIndex++
                    }
                    yield(SplQpdlEncoder.buildPageEndFooter(settings.copies))
                    yield(pjlFooter)
                }

                usbPrinterManager.streamPrintJob(
                    chunks = chunks,
                    estimatedTotalBytes = 0L
                ) { _, _ -> }
            } finally {
                bandBitmap.recycle()
            }
        } finally {
            photo.recycle()
        }
    }

    /**
     * Streams a PWG 5102.4 Raster (`image/pwg-raster`) file page-by-page into the existing
     * [MonochromeProcessor] + [SplQpdlEncoder] + [UsbPrinterManager] pipeline using bounded
     * horizontal band bitmaps so large 600-DPI AirPrint/Mopria jobs stay memory-safe.
     */
    private suspend fun streamPwgRasterFile(
        file: File,
        jobTitle: String,
        settings: PrintSettings,
        ditherMode: DitherMode,
        onPageCount: (Int) -> Unit
    ): Result<Long> {
        val xDpi = settings.quality.xDpi
        val yDpi = settings.quality.yDpi
        val pjlHeader = SplQpdlEncoder.buildPjlHeader(settings.quality, jobTitle)
        val pjlFooter = SplQpdlEncoder.buildPjlFooter()

        // Collect encoded page packets band-by-band inside a lazy streaming sequence
        val encodedPages = mutableListOf<List<ByteArray>>()
        var decodedPageCount = 0

        FileInputStream(file).use { fis ->
            var currentPageChunks = mutableListOf<ByteArray>()
            var pageW = 0
            var pageH = 0
            var dstBandBitmap: Bitmap? = null
            var dstCanvas: Canvas? = null
            var srcBandBitmap: Bitmap? = null
            var ditherer: MonochromeProcessor.StreamingBandDitherer? = null
            var dstBandY = 0
            var dstBandIndex = 0

            fun flushCurrentDstBand(isLast: Boolean) {
                val bmp = dstBandBitmap ?: return
                val d = ditherer ?: return
                val bandH = minOf(SplQpdlEncoder.BAND_HEIGHT_LINES, pageH - dstBandY)
                if (bandH <= 0) return
                val packed = d.ditherBand(bmp, bandH, dstBandY)
                val widthBytes = (pageW + 7) / 8
                if (settings.dialect.compByte != 0x11 ||
                    !Algo0x11Encoder.isBandEmpty(packed, widthBytes, bandH)
                ) {
                    currentPageChunks.add(
                        SplQpdlEncoder.encodeBandRecord(
                            bandIndex = dstBandIndex,
                            packedBand1bpp = packed,
                            widthPx = pageW,
                            bandHeight = bandH,
                            dialect = settings.dialect,
                            isLastBand = isLast
                        )
                    )
                }
                dstBandY += bandH
                dstBandIndex++
                bmp.eraseColor(Color.WHITE)
            }

            decodedPageCount = PwgRasterDecoder.decodeStream(
                rawInput = fis,
                maxBandHeight = SplQpdlEncoder.BAND_HEIGHT_LINES,
                onPageStart = { _, header ->
                    currentPageChunks = mutableListOf()
                    val dims = MonochromeProcessor.resolvePhysicalPrinterDimensions(
                        paperSize = settings.paperSize,
                        xDpi = xDpi,
                        yDpi = yDpi
                    )
                    pageW = dims.first
                    pageH = dims.second
                    dstBandY = 0
                    dstBandIndex = 0
                    dstBandBitmap = Bitmap.createBitmap(
                        pageW,
                        SplQpdlEncoder.BAND_HEIGHT_LINES,
                        Bitmap.Config.ARGB_8888
                    ).also { it.eraseColor(Color.WHITE) }
                    dstCanvas = Canvas(dstBandBitmap!!)
                    srcBandBitmap = Bitmap.createBitmap(
                        header.widthPx,
                        SplQpdlEncoder.BAND_HEIGHT_LINES,
                        Bitmap.Config.ARGB_8888
                    )
                    ditherer = MonochromeProcessor.StreamingBandDitherer(
                        widthPx = pageW,
                        brightness = 0f,
                        contrast = 1.0f,
                        ditherMode = ditherMode
                    )
                    currentPageChunks.add(SplQpdlEncoder.buildPageStartHeader(pageW, pageH, settings))
                },
                onBand = { _, header, bandY, bandHeight, argbPixels ->
                    val srcBmp = srcBandBitmap ?: return@decodeStream
                    val canvas = dstCanvas ?: return@decodeStream
                    PwgRasterDecoder.copyArgbToBitmap(argbPixels, header.widthPx, bandHeight, srcBmp)

                    val scaleY = pageH.toFloat() / header.heightPx.toFloat().coerceAtLeast(1f)
                    val targetTop = (bandY * scaleY).roundToInt()
                    val targetBottom = ((bandY + bandHeight) * scaleY).roundToInt().coerceAtMost(pageH)

                    while (dstBandY < pageH && dstBandY + SplQpdlEncoder.BAND_HEIGHT_LINES <= targetTop) {
                        flushCurrentDstBand(isLast = false)
                    }

                    var curTop = targetTop
                    while (curTop < targetBottom && dstBandY < pageH) {
                        val bandEnd = minOf(pageH, dstBandY + SplQpdlEncoder.BAND_HEIGHT_LINES)
                        val overlapBottom = minOf(targetBottom, bandEnd)
                        if (overlapBottom > curTop) {
                            val srcSubTop = ((curTop / scaleY) - bandY).roundToInt().coerceIn(0, bandHeight - 1)
                            val srcSubBottom = ((overlapBottom / scaleY) - bandY).roundToInt()
                                .coerceIn(srcSubTop + 1, bandHeight)
                            val srcRect = Rect(0, srcSubTop, header.widthPx, srcSubBottom)
                            val dstRect = Rect(0, curTop - dstBandY, pageW, overlapBottom - dstBandY)
                            canvas.drawBitmap(srcBmp, srcRect, dstRect, null)
                        }
                        curTop = overlapBottom
                        if (curTop >= bandEnd && bandEnd < pageH) {
                            flushCurrentDstBand(isLast = false)
                        }
                    }
                },
                onPageEnd = { _, _ ->
                    while (dstBandY < pageH) {
                        val isLast = (dstBandY + SplQpdlEncoder.BAND_HEIGHT_LINES >= pageH)
                        flushCurrentDstBand(isLast = isLast)
                    }
                    currentPageChunks.add(SplQpdlEncoder.buildPageEndFooter(settings.copies))
                    encodedPages.add(currentPageChunks)
                    dstBandBitmap?.recycle()
                    srcBandBitmap?.recycle()
                    dstBandBitmap = null
                    srcBandBitmap = null
                    dstCanvas = null
                    ditherer = null
                }
            )
        }

        if (decodedPageCount <= 0) {
            return Result.failure(IllegalStateException("PWG Raster stream contained no pages"))
        }
        onPageCount(decodedPageCount)

        val chunks = sequence {
            yield(pjlHeader)
            for (pageChunks in encodedPages) {
                for (chunk in pageChunks) {
                    yield(chunk)
                }
            }
            yield(pjlFooter)
        }
        return usbPrinterManager.streamPrintJob(chunks = chunks, estimatedTotalBytes = 0L) { _, _ -> }
    }

    private fun sniffDocumentFormat(file: File, declaredFormat: String): String {
        val normalized = declaredFormat.trim().lowercase()
        if (normalized != "application/octet-stream" && normalized.isNotEmpty()) {
            return normalized
        }
        val magic = ByteArray(8)
        val read = runCatching {
            RandomAccessFile(file, "r").use { raf -> raf.read(magic) }
        }.getOrDefault(0)
        if (read >= 4) {
            if (magic[0] == '%'.code.toByte() &&
                magic[1] == 'P'.code.toByte() &&
                magic[2] == 'D'.code.toByte() &&
                magic[3] == 'F'.code.toByte()
            ) {
                return "application/pdf"
            }
            if (magic[0] == 'R'.code.toByte() &&
                magic[1] == 'a'.code.toByte() &&
                magic[2] == 'S'.code.toByte() &&
                magic[3] == '2'.code.toByte()
            ) {
                return "image/pwg-raster"
            }
            if (read >= 8 &&
                magic[0] == 'U'.code.toByte() &&
                magic[1] == 'N'.code.toByte() &&
                magic[2] == 'I'.code.toByte() &&
                magic[3] == 'R'.code.toByte() &&
                magic[4] == 'A'.code.toByte() &&
                magic[5] == 'S'.code.toByte() &&
                magic[6] == 'T'.code.toByte() &&
                magic[7] == 0.toByte()
            ) {
                return "image/urf"
            }
            if ((magic[0].toInt() and 0xFF) == 0xFF && (magic[1].toInt() and 0xFF) == 0xD8) {
                return "image/jpeg"
            }
            if ((magic[0].toInt() and 0xFF) == 0x89 &&
                magic[1] == 'P'.code.toByte() &&
                magic[2] == 'N'.code.toByte() &&
                magic[3] == 'G'.code.toByte()
            ) {
                return "image/png"
            }
        }
        return "application/pdf"
    }

    private fun resolveDocTypeLabel(mime: String): String {
        return when (mime.lowercase()) {
            "application/pdf" -> DocumentType.PDF.displayLabel
            "image/urf" -> "Apple URF"
            "image/pwg-raster" -> "PWG Raster"
            "image/jpeg", "image/png" -> DocumentType.PHOTO.displayLabel
            else -> "Network"
        }
    }

    private suspend fun recordNetworkJob(
        request: IncomingIppPrintRequest,
        docType: String,
        pageCount: Int,
        settings: PrintSettings,
        bytesSent: Long,
        startMs: Long,
        status: PrintJobStatus,
        error: String?
    ) {
        historyRepository.recordJob(
            PrintJobRecord(
                fileName = request.jobName,
                documentType = docType,
                pageCount = pageCount,
                copies = settings.copies,
                paperSize = settings.paperSize.label,
                qualityLabel = settings.quality.label,
                bytesTransferred = bytesSent,
                durationMs = System.currentTimeMillis() - startMs,
                status = status.name,
                errorMessage = error,
                sourceOrigin = PrintJobSource.NETWORK_IPP.name,
                clientIp = request.clientIp
            )
        )
    }
}
