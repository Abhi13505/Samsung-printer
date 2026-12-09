package com.example.network

import com.example.model.PaperSize
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Snapshot of the local USB printer state exposed to IPP clients.
 */
data class IppPrinterSnapshot(
    val printerName: String,
    val makeAndModel: String,
    val printerUri: String,
    val printerUuid: String,
    val ippPrinterState: Int,
    val stateReasons: List<String>,
    val acceptingJobs: Boolean
)

/**
 * Metadata and temporary payload for a print job received via IPP Print-Job.
 */
data class IncomingIppPrintRequest(
    val jobId: Int,
    val jobName: String,
    val documentFormat: String,
    val copies: Int,
    val paperSize: PaperSize,
    val clientIp: String,
    val documentFile: File
)

/**
 * Outcome returned by the underlying print pipeline after processing an IPP job.
 */
data class IppPrintExecutionResult(
    val success: Boolean,
    val cancelled: Boolean = false,
    val pagesPrinted: Int = 0,
    val bytesTransferred: Long = 0L,
    val errorReason: String? = null
)

/**
 * Abstraction over the document-to-USB printing pipeline so [IppRequestHandler] can be
 * thoroughly unit-tested without real USB hardware or Android sockets.
 */
interface IppPrintPipeline {
    fun currentPrinterSnapshot(): IppPrinterSnapshot
    suspend fun executePrintJob(request: IncomingIppPrintRequest): IppPrintExecutionResult
}

/**
 * Tracks an in-memory IPP job for Get-Jobs, Get-Job-Attributes, and Cancel-Job queries.
 */
data class IppJobEntry(
    val jobId: Int,
    val jobName: String,
    val clientIp: String,
    val documentFormat: String,
    val createdAtSec: Int,
    @Volatile var state: Int = IppCodec.JOB_STATE_PENDING,
    @Volatile var stateReason: String = "job-incoming",
    @Volatile var completedAtSec: Int? = null,
    @Volatile var activeCoroutineJob: Job? = null
)

/**
 * Handles IPP/1.1 & IPP/2.0 operations:
 * - Get-Printer-Attributes (0x000B)
 * - Validate-Job (0x0004)
 * - Print-Job (0x0002)
 * - Get-Jobs (0x000A)
 * - Get-Job-Attributes (0x0009)
 * - Cancel-Job (0x0008)
 */
class IppRequestHandler(
    private val pipeline: IppPrintPipeline
) {
    companion object {
        val SUPPORTED_DOCUMENT_FORMATS = listOf(
            "application/pdf",
            "image/urf",
            "image/pwg-raster",
            "image/jpeg",
            "image/png",
            "application/octet-stream"
        )

        val SUPPORTED_OPERATIONS = listOf(
            IppCodec.OP_PRINT_JOB,
            IppCodec.OP_VALIDATE_JOB,
            IppCodec.OP_CANCEL_JOB,
            IppCodec.OP_GET_JOB_ATTRIBUTES,
            IppCodec.OP_GET_JOBS,
            IppCodec.OP_GET_PRINTER_ATTRIBUTES
        )

        val SUPPORTED_MEDIA = listOf(
            "iso_a4_210x297mm",
            "na_letter_8.5x11in",
            "na_legal_8.5x14in",
            "iso_a5_148x210mm"
        )

        private const val MAX_TRACKED_JOBS = 50
    }

    private val jobIdCounter = AtomicInteger(1)
    private val startTimeMs = System.currentTimeMillis()
    private val jobs = ConcurrentHashMap<Int, IppJobEntry>()

    suspend fun handleRequest(
        request: IppCodec.IppRequest,
        clientIp: String,
        documentFile: File?
    ): ByteArray {
        return when (request.operationId) {
            IppCodec.OP_GET_PRINTER_ATTRIBUTES -> handleGetPrinterAttributes(request)
            IppCodec.OP_VALIDATE_JOB -> handleValidateJob(request)
            IppCodec.OP_PRINT_JOB -> handlePrintJob(request, clientIp, documentFile)
            IppCodec.OP_GET_JOBS -> handleGetJobs(request)
            IppCodec.OP_GET_JOB_ATTRIBUTES -> handleGetJobAttributes(request)
            IppCodec.OP_CANCEL_JOB -> handleCancelJob(request)
            else -> buildSimpleErrorResponse(
                request = request,
                statusCode = IppCodec.STATUS_SERVER_ERROR_OPERATION_NOT_SUPPORTED,
                message = "Operation 0x${request.operationId.toString(16)} is not supported"
            )
        }
    }

    private fun handleGetPrinterAttributes(request: IppCodec.IppRequest): ByteArray {
        val snapshot = pipeline.currentPrinterSnapshot()
        val uptimeSec = ((System.currentTimeMillis() - startTimeMs) / 1000L).toInt().coerceAtLeast(1)
        val queuedCount = jobs.values.count {
            it.state == IppCodec.JOB_STATE_PENDING || it.state == IppCodec.JOB_STATE_PROCESSING
        }
        val effectiveState = if (queuedCount > 0 && snapshot.acceptingJobs) {
            IppCodec.PRINTER_STATE_PROCESSING
        } else {
            snapshot.ippPrinterState
        }
        val uuidUrn = if (snapshot.printerUuid.startsWith("urn:uuid:")) {
            snapshot.printerUuid
        } else {
            "urn:uuid:${snapshot.printerUuid}"
        }

        return IppCodec.encodeResponse(
            versionMajor = request.versionMajor,
            versionMinor = request.versionMinor,
            statusCode = IppCodec.STATUS_OK,
            requestId = request.requestId
        ) {
            group(IppCodec.TAG_OPERATION_ATTRIBUTES) {
                charset("attributes-charset", "utf-8")
                naturalLanguage("attributes-natural-language", "en")
            }
            group(IppCodec.TAG_PRINTER_ATTRIBUTES) {
                uri("printer-uri-supported", snapshot.printerUri)
                keyword("uri-authentication-supported", "none")
                keyword("uri-security-supported", "none")
                name("printer-name", snapshot.printerName)
                text("printer-make-and-model", snapshot.makeAndModel)
                text("printer-info", snapshot.printerName)
                uri("printer-uuid", uuidUrn)
                enumValue("printer-state", effectiveState)
                keywords("printer-state-reasons", snapshot.stateReasons.ifEmpty { listOf("none") })
                boolean("printer-is-accepting-jobs", snapshot.acceptingJobs)
                integer("queued-job-count", queuedCount)
                integer("printer-up-time", uptimeSec)
                keywords("ipp-versions-supported", listOf("1.1", "2.0"))
                enumValues("operations-supported", SUPPORTED_OPERATIONS)
                mimeType("document-format-default", "application/pdf")
                mimeTypes("document-format-supported", SUPPORTED_DOCUMENT_FORMATS)
                boolean("color-supported", false)
                keyword("print-color-mode-default", "monochrome")
                keywords("print-color-mode-supported", listOf("monochrome", "auto"))
                keyword("media-default", "iso_a4_210x297mm")
                keywords("media-supported", SUPPORTED_MEDIA)
                keyword("sides-default", "one-sided")
                keyword("sides-supported", "one-sided")
                integer("copies-default", 1)
                rangeOfInteger("copies-supported", 1, 99)
                resolution("printer-resolution-default", 600, 600)
                resolutions("printer-resolution-supported", listOf(300 to 300, 600 to 600))
                keywords("compression-supported", listOf("none"))
                charset("charset-configured", "utf-8")
                charset("charset-supported", "utf-8")
                naturalLanguage("natural-language-configured", "en")
                naturalLanguage("generated-natural-language-supported", "en")
                keyword("pdl-override-supported", "attempted")
                keywords(
                    "pwg-raster-document-type-supported",
                    listOf("black_1", "sgray_8", "srgb_8")
                )
                resolutions(
                    "pwg-raster-document-resolution-supported",
                    listOf(300 to 300, 600 to 600)
                )
                keywords(
                    "urf-supported",
                    listOf("V1.4", "W8", "SRGB24", "CP1", "RS300-600", "DM1")
                )
                keywords("printer-kind", listOf("document", "photo"))
                keywords("ipp-features-supported", listOf("airprint-1.7"))
            }
        }
    }

    private fun handleValidateJob(request: IppCodec.IppRequest): ByteArray {
        val snapshot = pipeline.currentPrinterSnapshot()
        val format = resolveDocumentFormat(request)

        if (!isFormatSupported(format)) {
            return buildSimpleErrorResponse(
                request = request,
                statusCode = IppCodec.STATUS_CLIENT_ERROR_DOCUMENT_FORMAT_NOT_SUPPORTED,
                message = "Unsupported document format: $format"
            )
        }
        if (!snapshot.acceptingJobs) {
            return buildSimpleErrorResponse(
                request = request,
                statusCode = IppCodec.STATUS_SERVER_ERROR_NOT_ACCEPTING_JOBS,
                message = "Printer is offline or not accepting jobs"
            )
        }

        return IppCodec.encodeResponse(
            versionMajor = request.versionMajor,
            versionMinor = request.versionMinor,
            statusCode = IppCodec.STATUS_OK,
            requestId = request.requestId
        ) {
            group(IppCodec.TAG_OPERATION_ATTRIBUTES) {
                charset("attributes-charset", "utf-8")
                naturalLanguage("attributes-natural-language", "en")
                text("status-message", "successful-ok")
            }
        }
    }

    private suspend fun handlePrintJob(
        request: IppCodec.IppRequest,
        clientIp: String,
        documentFile: File?
    ): ByteArray {
        val snapshot = pipeline.currentPrinterSnapshot()
        val format = resolveDocumentFormat(request)

        if (!isFormatSupported(format)) {
            return buildSimpleErrorResponse(
                request = request,
                statusCode = IppCodec.STATUS_CLIENT_ERROR_DOCUMENT_FORMAT_NOT_SUPPORTED,
                message = "Unsupported document format: $format"
            )
        }
        if (!snapshot.acceptingJobs) {
            return buildSimpleErrorResponse(
                request = request,
                statusCode = IppCodec.STATUS_SERVER_ERROR_NOT_ACCEPTING_JOBS,
                message = "USB printer is offline or unavailable"
            )
        }
        if (documentFile == null || !documentFile.exists() || documentFile.length() <= 0L) {
            return buildSimpleErrorResponse(
                request = request,
                statusCode = IppCodec.STATUS_CLIENT_ERROR_BAD_REQUEST,
                message = "Empty print document body"
            )
        }

        val jobId = jobIdCounter.getAndIncrement()
        val jobName = request.findStringAttribute("job-name")
            ?.takeIf { it.isNotBlank() }
            ?: "Network Print #$jobId"
        val copies = (request.findIntAttribute("copies") ?: 1).coerceIn(1, 99)
        val paperSize = mapIppMediaToPaperSize(request.findStringAttribute("media"))
        val nowSec = ((System.currentTimeMillis() - startTimeMs) / 1000L).toInt().coerceAtLeast(1)

        val executionJob = Job(currentCoroutineContext()[Job])
        val entry = IppJobEntry(
            jobId = jobId,
            jobName = jobName,
            clientIp = clientIp,
            documentFormat = format,
            createdAtSec = nowSec,
            state = IppCodec.JOB_STATE_PROCESSING,
            stateReason = "job-printing",
            activeCoroutineJob = executionJob
        )
        jobs[jobId] = entry
        trimOldJobs()

        val result = try {
            withContext(executionJob) {
                pipeline.executePrintJob(
                    IncomingIppPrintRequest(
                        jobId = jobId,
                        jobName = jobName,
                        documentFormat = format,
                        copies = copies,
                        paperSize = paperSize,
                        clientIp = clientIp,
                        documentFile = documentFile
                    )
                )
            }
        } catch (e: CancellationException) {
            if (currentCoroutineContext()[Job]?.isCancelled == true) throw e
            IppPrintExecutionResult(success = false, cancelled = true, errorReason = "Job cancelled")
        } catch (t: Throwable) {
            IppPrintExecutionResult(success = false, errorReason = t.message ?: "Print pipeline failure")
        } finally {
            executionJob.complete()
            entry.activeCoroutineJob = null
        }

        val doneSec = ((System.currentTimeMillis() - startTimeMs) / 1000L).toInt().coerceAtLeast(nowSec)
        entry.completedAtSec = doneSec
        val statusCode: Int
        val statusMessage: String

        when {
            result.cancelled || entry.state == IppCodec.JOB_STATE_CANCELED -> {
                entry.state = IppCodec.JOB_STATE_CANCELED
                entry.stateReason = "job-canceled-by-user"
                statusCode = IppCodec.STATUS_OK
                statusMessage = "Job canceled"
            }
            result.success -> {
                entry.state = IppCodec.JOB_STATE_COMPLETED
                entry.stateReason = "job-completed-successfully"
                statusCode = IppCodec.STATUS_OK
                statusMessage = "successful-ok"
            }
            else -> {
                entry.state = IppCodec.JOB_STATE_ABORTED
                entry.stateReason = "aborted-by-system"
                statusCode = IppCodec.STATUS_SERVER_ERROR_INTERNAL_ERROR
                statusMessage = result.errorReason ?: "USB print failed"
            }
        }

        val jobUri = buildJobUri(snapshot.printerUri, jobId)
        return IppCodec.encodeResponse(
            versionMajor = request.versionMajor,
            versionMinor = request.versionMinor,
            statusCode = statusCode,
            requestId = request.requestId
        ) {
            group(IppCodec.TAG_OPERATION_ATTRIBUTES) {
                charset("attributes-charset", "utf-8")
                naturalLanguage("attributes-natural-language", "en")
                text("status-message", statusMessage)
            }
            group(IppCodec.TAG_JOB_ATTRIBUTES) {
                uri("job-uri", jobUri)
                integer("job-id", jobId)
                enumValue("job-state", entry.state)
                keyword("job-state-reasons", entry.stateReason)
                name("job-name", entry.jobName)
            }
        }
    }

    private fun handleGetJobs(request: IppCodec.IppRequest): ByteArray {
        val snapshot = pipeline.currentPrinterSnapshot()
        val whichJobs = request.findStringAttribute("which-jobs")?.lowercase() ?: "not-completed"
        val limit = (request.findIntAttribute("limit") ?: 20).coerceIn(1, 50)

        val matching = jobs.values
            .filter { entry ->
                when (whichJobs) {
                    "completed" -> entry.state >= IppCodec.JOB_STATE_CANCELED
                    "all" -> true
                    else -> entry.state < IppCodec.JOB_STATE_CANCELED
                }
            }
            .sortedByDescending { it.jobId }
            .take(limit)

        return IppCodec.encodeResponse(
            versionMajor = request.versionMajor,
            versionMinor = request.versionMinor,
            statusCode = IppCodec.STATUS_OK,
            requestId = request.requestId
        ) {
            group(IppCodec.TAG_OPERATION_ATTRIBUTES) {
                charset("attributes-charset", "utf-8")
                naturalLanguage("attributes-natural-language", "en")
            }
            for (entry in matching) {
                group(IppCodec.TAG_JOB_ATTRIBUTES) {
                    uri("job-uri", buildJobUri(snapshot.printerUri, entry.jobId))
                    integer("job-id", entry.jobId)
                    name("job-name", entry.jobName)
                    enumValue("job-state", entry.state)
                    keyword("job-state-reasons", entry.stateReason)
                    integer("time-at-creation", entry.createdAtSec)
                    entry.completedAtSec?.let { integer("time-at-completed", it) }
                }
            }
        }
    }

    private fun handleGetJobAttributes(request: IppCodec.IppRequest): ByteArray {
        val jobId = resolveTargetJobId(request)
        val entry = jobId?.let { jobs[it] }
            ?: return buildSimpleErrorResponse(
                request = request,
                statusCode = IppCodec.STATUS_CLIENT_ERROR_NOT_FOUND,
                message = "Job not found"
            )
        val snapshot = pipeline.currentPrinterSnapshot()

        return IppCodec.encodeResponse(
            versionMajor = request.versionMajor,
            versionMinor = request.versionMinor,
            statusCode = IppCodec.STATUS_OK,
            requestId = request.requestId
        ) {
            group(IppCodec.TAG_OPERATION_ATTRIBUTES) {
                charset("attributes-charset", "utf-8")
                naturalLanguage("attributes-natural-language", "en")
            }
            group(IppCodec.TAG_JOB_ATTRIBUTES) {
                uri("job-uri", buildJobUri(snapshot.printerUri, entry.jobId))
                integer("job-id", entry.jobId)
                name("job-name", entry.jobName)
                uri("job-printer-uri", snapshot.printerUri)
                enumValue("job-state", entry.state)
                keyword("job-state-reasons", entry.stateReason)
                integer("time-at-creation", entry.createdAtSec)
                entry.completedAtSec?.let { integer("time-at-completed", it) }
            }
        }
    }

    private fun handleCancelJob(request: IppCodec.IppRequest): ByteArray {
        val jobId = resolveTargetJobId(request)
        val entry = jobId?.let { jobs[it] }
            ?: return buildSimpleErrorResponse(
                request = request,
                statusCode = IppCodec.STATUS_CLIENT_ERROR_NOT_FOUND,
                message = "Job not found"
            )

        if (entry.state >= IppCodec.JOB_STATE_CANCELED) {
            return buildSimpleErrorResponse(
                request = request,
                statusCode = IppCodec.STATUS_CLIENT_ERROR_NOT_POSSIBLE,
                message = "Job #$jobId already finished and cannot be canceled"
            )
        }

        entry.state = IppCodec.JOB_STATE_CANCELED
        entry.stateReason = "job-canceled-by-user"
        entry.activeCoroutineJob?.cancel()

        return IppCodec.encodeResponse(
            versionMajor = request.versionMajor,
            versionMinor = request.versionMinor,
            statusCode = IppCodec.STATUS_OK,
            requestId = request.requestId
        ) {
            group(IppCodec.TAG_OPERATION_ATTRIBUTES) {
                charset("attributes-charset", "utf-8")
                naturalLanguage("attributes-natural-language", "en")
                text("status-message", "Job #$jobId canceled")
            }
        }
    }

    private fun resolveTargetJobId(request: IppCodec.IppRequest): Int? {
        request.findIntAttribute("job-id")?.let { return it }
        val jobUri = request.findStringAttribute("job-uri") ?: return null
        return jobUri.substringAfterLast('/').toIntOrNull()
    }

    private fun resolveDocumentFormat(request: IppCodec.IppRequest): String {
        return request.findStringAttribute("document-format")
            ?.trim()
            ?.lowercase()
            ?.takeIf { it.isNotEmpty() }
            ?: "application/pdf"
    }

    private fun isFormatSupported(format: String): Boolean {
        return SUPPORTED_DOCUMENT_FORMATS.any { it.equals(format, ignoreCase = true) }
    }

    private fun mapIppMediaToPaperSize(media: String?): PaperSize {
        val m = media?.lowercase() ?: return PaperSize.A4
        return when {
            m.contains("letter") -> PaperSize.LETTER
            m.contains("legal") -> PaperSize.LEGAL
            m.contains("a5") -> PaperSize.A5
            else -> PaperSize.A4
        }
    }

    private fun buildJobUri(printerUri: String, jobId: Int): String {
        return "${printerUri.trimEnd('/')}/jobs/$jobId"
    }

    private fun buildSimpleErrorResponse(
        request: IppCodec.IppRequest,
        statusCode: Int,
        message: String
    ): ByteArray {
        return IppCodec.encodeResponse(
            versionMajor = request.versionMajor,
            versionMinor = request.versionMinor,
            statusCode = statusCode,
            requestId = request.requestId
        ) {
            group(IppCodec.TAG_OPERATION_ATTRIBUTES) {
                charset("attributes-charset", "utf-8")
                naturalLanguage("attributes-natural-language", "en")
                text("status-message", message)
            }
        }
    }

    private fun trimOldJobs() {
        if (jobs.size <= MAX_TRACKED_JOBS) return
        val toRemove = jobs.keys.sorted().take(jobs.size - MAX_TRACKED_JOBS)
        toRemove.forEach { jobs.remove(it) }
    }

    /** Exposed for unit tests to inspect tracked job state. */
    internal fun getTrackedJob(jobId: Int): IppJobEntry? = jobs[jobId]
}
