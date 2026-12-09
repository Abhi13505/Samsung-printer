package com.example

import com.example.model.PaperSize
import com.example.network.AirPrintMdnsResponder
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
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress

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
                listOf("application/pdf", "image/urf", "image/pwg-raster", "image/jpeg", "image/png")
            )
        )
        assertTrue(printerGroup.allStrings("urf-supported").contains("W8"))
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

    @Test
    fun `airprint mdns responder answers iOS _universal subtype PTR query with PTR SRV TXT and A records`() {
        val responder = AirPrintMdnsResponder()
        val ipv4 = InetAddress.getByAddress(byteArrayOf(192.toByte(), 168.toByte(), 1, 50)) as Inet4Address
        val config = AirPrintMdnsResponder.ServiceConfig(
            instanceName = "Samsung SCX-3200",
            printerModel = "Samsung SCX-3200",
            port = 8631,
            printerUuid = "12345678-1234-4123-8123-123456789abc",
            ipv4Address = ipv4,
            networkInterface = null
        )

        // Build an authentic iOS AirPrint mDNS PTR query for `_universal._sub._ipp._tcp.local.` with QU bit set
        val queryOut = ByteArrayOutputStream()
        queryOut.write(byteArrayOf(0x00, 0x00)) // txId
        queryOut.write(byteArrayOf(0x00, 0x00)) // flags (query)
        queryOut.write(byteArrayOf(0x00, 0x01)) // qdCount = 1
        queryOut.write(byteArrayOf(0x00, 0x00, 0x00, 0x00, 0x00, 0x00)) // an, ns, ar = 0
        queryOut.write(responder.encodeDnsName(AirPrintMdnsResponder.AIRPRINT_SUBTYPE_LABELS))
        queryOut.write(byteArrayOf(0x00, AirPrintMdnsResponder.TYPE_PTR.toByte())) // QTYPE = PTR
        queryOut.write(byteArrayOf(0x80.toByte(), 0x01)) // QCLASS = IN | QU
        val rawQuery = queryOut.toByteArray()

        val parsed = responder.parseDnsQuery(rawQuery)
        assertNotNull(parsed)
        assertTrue(parsed!!.isQuery)
        assertEquals(1, parsed.questions.size)
        assertEquals("_universal._sub._ipp._tcp.local", parsed.questions[0].normalizedName)
        assertTrue(parsed.questions[0].unicastRequested)

        val response = responder.buildResponseForQuery(config, parsed, legacyUnicast = false)
        assertNotNull(response)
        val bytes = response!!

        // Verify RFC 6762 DNS response header: QR=1, AA=1 (0x8400), ANCOUNT=2, ARCOUNT=3 (SRV+TXT+A)
        val flags = ((bytes[2].toInt() and 0xFF) shl 8) or (bytes[3].toInt() and 0xFF)
        val anCount = ((bytes[6].toInt() and 0xFF) shl 8) or (bytes[7].toInt() and 0xFF)
        val arCount = ((bytes[10].toInt() and 0xFF) shl 8) or (bytes[11].toInt() and 0xFF)
        assertEquals(0x8400, flags)
        assertEquals(2, anCount)
        assertEquals(3, arCount)

        // Verify mandatory AirPrint TXT records are encoded inside the DNS packet
        val asciiPayload = String(bytes, Charsets.ISO_8859_1)
        assertTrue(asciiPayload.contains("txtvers=1"))
        assertTrue(asciiPayload.contains("rp=ipp/print"))
        assertTrue(asciiPayload.contains("image/urf"))
        assertTrue(asciiPayload.contains("URF=V1.4,W8"))
        assertTrue(asciiPayload.contains("UUID=12345678-1234-4123-8123-123456789abc"))
    }

    @Test
    fun `pwg raster decoder also decodes Apple UNIRAST image_urf streams including 0x80 white fill`() {
        val w = 8
        val h = 2
        val out = ByteArrayOutputStream()
        // 12-byte UNIRAST file header: "UNIRAST\0" + 1 page (BE)
        out.write("UNIRAST".toByteArray(Charsets.US_ASCII))
        out.write(0)
        out.write(byteArrayOf(0, 0, 0, 1))
        // 32-byte URF page header: 8bpp, colorSpace 0 (W8), width=8, height=2, dpi=600
        val hdr = ByteArray(32)
        hdr[0] = 8 // 8 bpp
        hdr[1] = 0 // W8 grayscale
        hdr[15] = w.toByte()
        hdr[19] = h.toByte()
        hdr[22] = (600 ushr 8).toByte()
        hdr[23] = (600 and 0xFF).toByte()
        out.write(hdr)

        // Row 0: repeat 0 (1 line), repeat 2x gray=0x20 (ctrl=1, val=0x20), then 0x80 = fill remaining 6 pixels white (0xFF)
        out.write(0)
        out.write(1)
        out.write(0x20)
        out.write(0x80)
        // Row 1: repeat 0 (1 line), 0x80 = whole line white (0xFF)
        out.write(0)
        out.write(0x80)

        val decoded = ByteArray(w * h)
        var dpi = 0
        val pages = PwgRasterDecoder.decodeStream(
            rawInput = ByteArrayInputStream(out.toByteArray()),
            maxBandHeight = 4,
            onBand = { _, header, bandY, bandH, argb ->
                dpi = header.xDpi
                for (r in 0 until bandH) {
                    for (x in 0 until w) {
                        decoded[(bandY + r) * w + x] = (argb[r * w + x] and 0xFF).toByte()
                    }
                }
            }
        )

        assertEquals(1, pages)
        assertEquals(600, dpi)
        assertEquals(0x20.toByte(), decoded[0])
        assertEquals(0x20.toByte(), decoded[1])
        for (i in 2 until w * h) {
            assertEquals(0xFF.toByte(), decoded[i])
        }
    }
}
