package com.example

import com.example.model.PaperSize
import com.example.network.IncomingIppPrintRequest
import com.example.network.IppCodec
import com.example.network.IppPrintExecutionResult
import com.example.network.IppPrintPipeline
import com.example.network.IppPrinterSnapshot
import com.example.network.IppRequestHandler
import com.example.network.PwgRasterDecoder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File

class IppServerUnitTest {

    private class FakeIppPrintPipeline(
        var snapshot: IppPrinterSnapshot = IppPrinterSnapshot(
            printerName = "Samsung SCX-3200",
            makeAndModel = "Samsung Electronics SCX-3200",
            printerUri = "ipp://192.168.1.50:8631/ipp/print",
            printerUuid = "12345678-1234-4123-8123-123456789abc",
            ippPrinterState = IppCodec.PRINTER_STATE_IDLE,
            stateReasons = listOf("none"),
            acceptingJobs = true
        ),
        var executor: suspend (IncomingIppPrintRequest) -> IppPrintExecutionResult = {
            IppPrintExecutionResult(success = true, pagesPrinted = 2, bytesTransferred = 48_000L)
        }
    ) : IppPrintPipeline {
        val capturedRequests = mutableListOf<IncomingIppPrintRequest>()
        override fun currentPrinterSnapshot(): IppPrinterSnapshot = snapshot
        override suspend fun executePrintJob(request: IncomingIppPrintRequest): IppPrintExecutionResult {
            capturedRequests.add(request)
            return executor(request)
        }
    }

    @Test
    fun `get printer attributes returns full IPP 1_1 and 2_0 capabilities and live USB state`() = runBlocking {
        val fakePipeline = FakeIppPrintPipeline()
        val handler = IppRequestHandler(fakePipeline)

        val rawReq = IppCodec.encodeRequest(
            versionMajor = 2,
            versionMinor = 0,
            operationId = IppCodec.OP_GET_PRINTER_ATTRIBUTES,
            requestId = 42
        ) {
            group(IppCodec.TAG_OPERATION_ATTRIBUTES) {
                charset("attributes-charset", "utf-8")
                naturalLanguage("attributes-natural-language", "en")
                uri("printer-uri", "ipp://192.168.1.50:8631/ipp/print")
            }
        }

        val (parsedReq, trailing) = IppCodec.parseRequestBytes(rawReq)
        assertEquals(IppCodec.OP_GET_PRINTER_ATTRIBUTES, parsedReq.operationId)
        assertEquals(42, parsedReq.requestId)
        assertEquals(0, trailing.size)

        val respBytes = handler.handleRequest(parsedReq, "192.168.1.99", null)
        val resp = IppCodec.parseResponseBytes(respBytes)

        assertEquals(IppCodec.STATUS_OK, resp.statusCode)
        assertEquals(42, resp.requestId)

        val printerGroup = resp.group(IppCodec.TAG_PRINTER_ATTRIBUTES)
        assertNotNull(printerGroup)
        assertEquals("ipp://192.168.1.50:8631/ipp/print", printerGroup!!.firstString("printer-uri-supported"))
        assertEquals("Samsung SCX-3200", printerGroup.firstString("printer-name"))
        assertEquals(IppCodec.PRINTER_STATE_IDLE, printerGroup.firstInt("printer-state"))
        assertEquals(true, printerGroup.firstBoolean("printer-is-accepting-jobs"))
        assertEquals(false, printerGroup.firstBoolean("color-supported"))
        assertEquals(
            "urn:uuid:12345678-1234-4123-8123-123456789abc",
            printerGroup.firstString("printer-uuid")
        )
        assertTrue(printerGroup.allStrings("ipp-versions-supported").containsAll(listOf("1.1", "2.0")))
        assertTrue(
            printerGroup.allInts("operations-supported").containsAll(
                listOf(
                    IppCodec.OP_PRINT_JOB,
                    IppCodec.OP_VALIDATE_JOB,
                    IppCodec.OP_CANCEL_JOB,
                    IppCodec.OP_GET_JOBS,
                    IppCodec.OP_GET_PRINTER_ATTRIBUTES
                )
            )
        )
        assertTrue(
            printerGroup.allStrings("document-format-supported").containsAll(
                listOf("application/pdf", "image/pwg-raster", "image/jpeg", "image/png")
            )
        )
        assertTrue(
            printerGroup.allStrings("media-supported").containsAll(
                listOf("iso_a4_210x297mm", "na_letter_8.5x11in")
            )
        )

        // Reflect USB offline state dynamically
        fakePipeline.snapshot = fakePipeline.snapshot.copy(
            ippPrinterState = IppCodec.PRINTER_STATE_STOPPED,
            stateReasons = listOf("shutdown"),
            acceptingJobs = false
        )
        val offlineResp = IppCodec.parseResponseBytes(handler.handleRequest(parsedReq, "192.168.1.99", null))
        val offlineGroup = offlineResp.group(IppCodec.TAG_PRINTER_ATTRIBUTES)!!
        assertEquals(IppCodec.PRINTER_STATE_STOPPED, offlineGroup.firstInt("printer-state"))
        assertEquals(false, offlineGroup.firstBoolean("printer-is-accepting-jobs"))
        assertEquals(listOf("shutdown"), offlineGroup.allStrings("printer-state-reasons"))
    }

    @Test
    fun `validate job accepts supported formats and rejects unsupported formats or offline printer`() = runBlocking {
        val fakePipeline = FakeIppPrintPipeline()
        val handler = IppRequestHandler(fakePipeline)

        val validPdfReq = IppCodec.parseRequestBytes(
            IppCodec.encodeRequest(operationId = IppCodec.OP_VALIDATE_JOB, requestId = 10) {
                group(IppCodec.TAG_OPERATION_ATTRIBUTES) {
                    charset("attributes-charset", "utf-8")
                    naturalLanguage("attributes-natural-language", "en")
                    mimeType("document-format", "application/pdf")
                }
            }
        ).first
        val okResp = IppCodec.parseResponseBytes(handler.handleRequest(validPdfReq, "192.168.1.15", null))
        assertEquals(IppCodec.STATUS_OK, okResp.statusCode)

        val badFormatReq = IppCodec.parseRequestBytes(
            IppCodec.encodeRequest(operationId = IppCodec.OP_VALIDATE_JOB, requestId = 11) {
                group(IppCodec.TAG_OPERATION_ATTRIBUTES) {
                    charset("attributes-charset", "utf-8")
                    naturalLanguage("attributes-natural-language", "en")
                    mimeType("document-format", "application/postscript")
                }
            }
        ).first
        val badResp = IppCodec.parseResponseBytes(handler.handleRequest(badFormatReq, "192.168.1.15", null))
        assertEquals(IppCodec.STATUS_CLIENT_ERROR_DOCUMENT_FORMAT_NOT_SUPPORTED, badResp.statusCode)

        fakePipeline.snapshot = fakePipeline.snapshot.copy(acceptingJobs = false)
        val offlineResp = IppCodec.parseResponseBytes(handler.handleRequest(validPdfReq, "192.168.1.15", null))
        assertEquals(IppCodec.STATUS_SERVER_ERROR_NOT_ACCEPTING_JOBS, offlineResp.statusCode)
    }

    @Test
    fun `print job hands PDF payload to pipeline and reports real completion or failure status`() = runBlocking {
        val fakePipeline = FakeIppPrintPipeline()
        val handler = IppRequestHandler(fakePipeline)
        val fakePdfBytes = "%PDF-1.4\n%%EOF\n".toByteArray(Charsets.US_ASCII)

        val rawPrintReq = IppCodec.encodeRequest(
            versionMajor = 2,
            versionMinor = 0,
            operationId = IppCodec.OP_PRINT_JOB,
            requestId = 101,
            documentBytes = fakePdfBytes
        ) {
            group(IppCodec.TAG_OPERATION_ATTRIBUTES) {
                charset("attributes-charset", "utf-8")
                naturalLanguage("attributes-natural-language", "en")
                uri("printer-uri", "ipp://192.168.1.50:8631/ipp/print")
                name("job-name", "BoardingPass.pdf")
                mimeType("document-format", "application/pdf")
            }
            group(IppCodec.TAG_JOB_ATTRIBUTES) {
                integer("copies", 2)
                keyword("media", "na_letter_8.5x11in")
            }
        }

        val (parsedReq, payload) = IppCodec.parseRequestBytes(rawPrintReq)
        assertArrayEquals(fakePdfBytes, payload)

        val tempFile = File.createTempFile("ipp_test_", ".pdf").apply {
            writeBytes(payload)
            deleteOnExit()
        }

        val respBytes = handler.handleRequest(parsedReq, "192.168.1.44", tempFile)
        val resp = IppCodec.parseResponseBytes(respBytes)

        assertEquals(IppCodec.STATUS_OK, resp.statusCode)
        assertEquals(1, fakePipeline.capturedRequests.size)
        val captured = fakePipeline.capturedRequests.single()
        assertEquals("BoardingPass.pdf", captured.jobName)
        assertEquals(2, captured.copies)
        assertEquals(PaperSize.LETTER, captured.paperSize)
        assertEquals("192.168.1.44", captured.clientIp)
        assertEquals("application/pdf", captured.documentFormat)

        val jobGroup = resp.group(IppCodec.TAG_JOB_ATTRIBUTES)!!
        val jobId = jobGroup.firstInt("job-id")!!
        assertEquals(1, jobId)
        assertEquals(IppCodec.JOB_STATE_COMPLETED, jobGroup.firstInt("job-state"))
        assertEquals("job-completed-successfully", jobGroup.firstString("job-state-reasons"))

        // Verify Get-Jobs & Get-Job-Attributes report the completed job
        val getJobsReq = IppCodec.parseRequestBytes(
            IppCodec.encodeRequest(operationId = IppCodec.OP_GET_JOBS, requestId = 102) {
                group(IppCodec.TAG_OPERATION_ATTRIBUTES) {
                    charset("attributes-charset", "utf-8")
                    naturalLanguage("attributes-natural-language", "en")
                    keyword("which-jobs", "completed")
                }
            }
        ).first
        val jobsResp = IppCodec.parseResponseBytes(handler.handleRequest(getJobsReq, "192.168.1.44", null))
        assertEquals(IppCodec.STATUS_OK, jobsResp.statusCode)
        assertEquals(1, jobsResp.groups(IppCodec.TAG_JOB_ATTRIBUTES).size)

        // Verify Cancel-Job rejects canceling an already-completed job
        val cancelCompletedReq = IppCodec.parseRequestBytes(
            IppCodec.encodeRequest(operationId = IppCodec.OP_CANCEL_JOB, requestId = 103) {
                group(IppCodec.TAG_OPERATION_ATTRIBUTES) {
                    charset("attributes-charset", "utf-8")
                    naturalLanguage("attributes-natural-language", "en")
                    integer("job-id", jobId)
                }
            }
        ).first
        val cancelCompletedResp = IppCodec.parseResponseBytes(
            handler.handleRequest(cancelCompletedReq, "192.168.1.44", null)
        )
        assertEquals(IppCodec.STATUS_CLIENT_ERROR_NOT_POSSIBLE, cancelCompletedResp.statusCode)

        // Verify pipeline failure maps to ABORTED + server-error-internal-error
        fakePipeline.executor = {
            IppPrintExecutionResult(success = false, errorReason = "Paper tray empty")
        }
        val failResp = IppCodec.parseResponseBytes(handler.handleRequest(parsedReq, "192.168.1.44", tempFile))
        assertEquals(IppCodec.STATUS_SERVER_ERROR_INTERNAL_ERROR, failResp.statusCode)
        assertEquals(
            IppCodec.JOB_STATE_ABORTED,
            failResp.group(IppCodec.TAG_JOB_ATTRIBUTES)!!.firstInt("job-state")
        )
        assertTrue(
            failResp.group(IppCodec.TAG_OPERATION_ATTRIBUTES)!!
                .firstString("status-message")!!
                .contains("Paper tray empty")
        )
    }

    @Test
    fun `cancel job aborts an actively processing print job cleanly`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val fakePipeline = FakeIppPrintPipeline(
            executor = {
                started.complete(Unit)
                gate.await()
                IppPrintExecutionResult(success = true)
            }
        )
        val handler = IppRequestHandler(fakePipeline)
        val tempFile = File.createTempFile("ipp_cancel_", ".pdf").apply {
            writeBytes("%PDF-1.4\n".toByteArray())
            deleteOnExit()
        }

        val printReq = IppCodec.parseRequestBytes(
            IppCodec.encodeRequest(operationId = IppCodec.OP_PRINT_JOB, requestId = 200) {
                group(IppCodec.TAG_OPERATION_ATTRIBUTES) {
                    charset("attributes-charset", "utf-8")
                    naturalLanguage("attributes-natural-language", "en")
                    name("job-name", "LargeBook.pdf")
                    mimeType("document-format", "application/pdf")
                }
            }
        ).first

        val printDeferred = async(Dispatchers.Default) {
            handler.handleRequest(printReq, "192.168.1.88", tempFile)
        }
        started.await()
        delay(20)

        val cancelReq = IppCodec.parseRequestBytes(
            IppCodec.encodeRequest(operationId = IppCodec.OP_CANCEL_JOB, requestId = 201) {
                group(IppCodec.TAG_OPERATION_ATTRIBUTES) {
                    charset("attributes-charset", "utf-8")
                    naturalLanguage("attributes-natural-language", "en")
                    integer("job-id", 1)
                }
            }
        ).first
        val cancelResp = IppCodec.parseResponseBytes(handler.handleRequest(cancelReq, "192.168.1.88", null))
        assertEquals(IppCodec.STATUS_OK, cancelResp.statusCode)

        val printResp = IppCodec.parseResponseBytes(printDeferred.await())
        assertEquals(
            IppCodec.JOB_STATE_CANCELED,
            printResp.group(IppCodec.TAG_JOB_ATTRIBUTES)!!.firstInt("job-state")
        )
        assertFalse(handler.getTrackedJob(1)?.activeCoroutineJob?.isActive == true)
    }

    @Test
    fun `pwg raster decoder decodes RaS2 header and PackBits grayscale scanlines accurately`() {
        val w = 16
        val h = 8
        val gray = ByteArray(w * h) { idx -> ((idx * 17) and 0xFF).toByte() }
        val encoded = PwgRasterDecoder.encodeGray8PageForTest(w, h, gray, dpi = 300)

        val decodedGray = ByteArray(w * h)
        var capturedDpi = 0
        val pages = PwgRasterDecoder.decodeStream(
            rawInput = ByteArrayInputStream(encoded),
            maxBandHeight = 4,
            onBand = { _, header, bandY, bandH, argbPixels ->
                capturedDpi = header.xDpi
                for (row in 0 until bandH) {
                    for (x in 0 until w) {
                        val px = argbPixels[row * w + x]
                        // Extract blue/gray channel (0..255)
                        decodedGray[(bandY + row) * w + x] = (px and 0xFF).toByte()
                    }
                }
            }
        )

        assertEquals(1, pages)
        assertEquals(300, capturedDpi)
        assertArrayEquals(gray, decodedGray)
    }
}
