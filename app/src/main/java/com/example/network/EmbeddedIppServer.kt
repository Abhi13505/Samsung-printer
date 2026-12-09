package com.example.network

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException

/**
 * Minimal embedded HTTP/1.1 + IPP server running inside [PrinterReadyService].
 * Attempts to bind standard IPP port 631 first across all local interfaces (0.0.0.0),
 * automatically falling back to unprivileged port 8631 on standard non-root Android devices.
 *
 * Handles `Expect: 100-continue`, `Transfer-Encoding: chunked`, and `Content-Length`
 * streams so Apple AirPrint, Mopria, CUPS, Android Print, and Windows IPP clients work reliably.
 */
class EmbeddedIppServer(
    private val cacheDir: File,
    private val handler: IppRequestHandler,
    private val scope: CoroutineScope,
    private val statusHtmlProvider: () -> String
) {
    companion object {
        const val STANDARD_IPP_PORT = 631
        const val FALLBACK_IPP_PORT = 8631
        private const val SOCKET_TIMEOUT_MS = 30_000
        private const val MAX_DOCUMENT_BYTES = 100L * 1024L * 1024L // 100 MB safety guard
    }

    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null

    @Volatile
    var boundPort: Int = 0
        private set

    /**
     * Binds the listening socket (631 -> 8631 -> ephemeral) and starts accepting HTTP/IPP requests.
     * @return the actual TCP port bound.
     */
    fun start(): Int {
        stop()
        val socket = bindBestPort()
        serverSocket = socket
        boundPort = socket.localPort

        acceptJob = scope.launch(Dispatchers.IO) {
            while (isActive && !socket.isClosed) {
                val client = try {
                    socket.accept()
                } catch (_: SocketException) {
                    break
                } catch (_: Throwable) {
                    continue
                }
                launch(Dispatchers.IO) {
                    handleClient(client)
                }
            }
        }
        return boundPort
    }

    fun stop() {
        acceptJob?.cancel()
        acceptJob = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        boundPort = 0
    }

    private fun bindBestPort(): ServerSocket {
        val candidatePorts = listOf(STANDARD_IPP_PORT, FALLBACK_IPP_PORT, 0)
        var lastError: Throwable? = null
        for (port in candidatePorts) {
            try {
                return ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress("0.0.0.0", port))
                }
            } catch (t: Throwable) {
                lastError = t
            }
        }
        throw IllegalStateException("Unable to bind IPP server socket", lastError)
    }

    private suspend fun handleClient(socket: Socket) {
        val clientIp = socket.inetAddress?.hostAddress ?: "unknown"
        var tempDocFile: File? = null
        try {
            socket.soTimeout = SOCKET_TIMEOUT_MS
            val input = BufferedInputStream(socket.getInputStream(), 16 * 1024)
            val output = socket.getOutputStream()

            val requestLine = readHttpLine(input) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) {
                writeHttpResponse(output, 400, "Bad Request", "text/plain", "Malformed HTTP request".toByteArray())
                return
            }
            val method = parts[0].uppercase()
            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = readHttpLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val key = line.substring(0, colon).trim().lowercase()
                    val value = line.substring(colon + 1).trim()
                    headers[key] = value
                }
            }

            // AirPrint / CUPS / Android Print frequently send Expect: 100-continue before body
            if (headers["expect"]?.contains("100-continue", ignoreCase = true) == true) {
                output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.US_ASCII))
                output.flush()
            }

            if (method == "GET" || method == "HEAD") {
                val html = statusHtmlProvider().toByteArray(Charsets.UTF_8)
                writeHttpResponse(
                    output = output,
                    statusCode = 200,
                    reason = "OK",
                    contentType = "text/html; charset=utf-8",
                    body = if (method == "HEAD") ByteArray(0) else html,
                    explicitContentLength = html.size
                )
                return
            }

            if (method != "POST") {
                writeHttpResponse(output, 405, "Method Not Allowed", "text/plain", "Only POST/GET supported".toByteArray())
                return
            }

            val isChunked = headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true
            val contentLength = headers["content-length"]?.toLongOrNull() ?: -1L

            val bodyStream: InputStream = when {
                isChunked -> ChunkedHttpInputStream(input)
                contentLength >= 0L -> BoundedInputStream(input, contentLength)
                else -> input
            }

            val ippRequest = try {
                IppCodec.parseRequestHeader(bodyStream)
            } catch (t: Throwable) {
                writeHttpResponse(
                    output,
                    400,
                    "Bad Request",
                    "text/plain",
                    "Invalid IPP request: ${t.message}".toByteArray()
                )
                return
            }

            // Stream remaining payload bytes directly to temp cache file for Print-Job
            if (ippRequest.operationId == IppCodec.OP_PRINT_JOB) {
                val file = File.createTempFile("ipp_job_", ".bin", cacheDir)
                tempDocFile = file
                streamToFile(bodyStream, file)
            } else {
                drainRemaining(bodyStream)
            }

            val ippResponse = handler.handleRequest(
                request = ippRequest,
                clientIp = clientIp,
                documentFile = tempDocFile
            )
            writeHttpResponse(
                output = output,
                statusCode = 200,
                reason = "OK",
                contentType = "application/ipp",
                body = ippResponse
            )
        } catch (_: Throwable) {
            // Client dropped connection or timed out; clean up quietly
        } finally {
            tempDocFile?.let { runCatching { it.delete() } }
            runCatching { socket.close() }
        }
    }

    private fun streamToFile(input: InputStream, target: File) {
        FileOutputStream(target).use { fos ->
            val buf = ByteArray(16 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                if (total > MAX_DOCUMENT_BYTES) {
                    throw IllegalStateException("Incoming print document exceeds 100 MB limit")
                }
                fos.write(buf, 0, n)
            }
            fos.flush()
        }
    }

    private fun drainRemaining(input: InputStream) {
        val buf = ByteArray(4096)
        while (input.read(buf) > 0) {
            // Drain unread body cleanly
        }
    }

    private fun writeHttpResponse(
        output: OutputStream,
        statusCode: Int,
        reason: String,
        contentType: String,
        body: ByteArray,
        explicitContentLength: Int = body.size
    ) {
        val header = buildString {
            append("HTTP/1.1 $statusCode $reason\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: $explicitContentLength\r\n")
            append("Server: Samsung-Printer-IPP/1.0\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(Charsets.US_ASCII))
        if (body.isNotEmpty()) {
            output.write(body)
        }
        output.flush()
    }

    private fun readHttpLine(input: InputStream): String? {
        val out = ByteArrayOutputStream(128)
        var prev = -1
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (out.size() == 0) null else out.toString(Charsets.US_ASCII.name())
            }
            if (b == '\n'.code) {
                val bytes = out.toByteArray()
                val len = if (bytes.isNotEmpty() && prev == '\r'.code) bytes.size - 1 else bytes.size
                return String(bytes, 0, len, Charsets.US_ASCII)
            }
            out.write(b)
            prev = b
        }
    }

    private class BoundedInputStream(
        private val delegate: InputStream,
        private var remaining: Long
    ) : InputStream() {
        override fun read(): Int {
            if (remaining <= 0L) return -1
            val b = delegate.read()
            if (b != -1) remaining--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0L) return -1
            val toRead = minOf(len.toLong(), remaining).toInt()
            val n = delegate.read(b, off, toRead)
            if (n > 0) remaining -= n
            return n
        }
    }

    private class ChunkedHttpInputStream(
        private val delegate: InputStream
    ) : InputStream() {
        private var chunkRemaining = 0L
        private var finished = false

        override fun read(): Int {
            val single = ByteArray(1)
            val n = read(single, 0, 1)
            return if (n <= 0) -1 else single[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (finished) return -1
            if (chunkRemaining == 0L) {
                val sizeLine = readLineAscii() ?: run {
                    finished = true
                    return -1
                }
                val hexPart = sizeLine.substringBefore(';').trim()
                val nextSize = hexPart.toLongOrNull(16) ?: 0L
                if (nextSize <= 0L) {
                    // Consume trailing empty line / trailer headers
                    while (true) {
                        val trailer = readLineAscii()
                        if (trailer.isNullOrEmpty()) break
                    }
                    finished = true
                    return -1
                }
                chunkRemaining = nextSize
            }

            val toRead = minOf(len.toLong(), chunkRemaining).toInt()
            val n = delegate.read(b, off, toRead)
            if (n <= 0) {
                finished = true
                return -1
            }
            chunkRemaining -= n
            if (chunkRemaining == 0L) {
                // Consume CRLF terminating this chunk
                readLineAscii()
            }
            return n
        }

        private fun readLineAscii(): String? {
            val out = ByteArrayOutputStream(32)
            var prev = -1
            while (true) {
                val ch = delegate.read()
                if (ch == -1) return if (out.size() == 0) null else out.toString(Charsets.US_ASCII.name())
                if (ch == '\n'.code) {
                    val raw = out.toByteArray()
                    val len = if (raw.isNotEmpty() && prev == '\r'.code) raw.size - 1 else raw.size
                    return String(raw, 0, len, Charsets.US_ASCII)
                }
                out.write(ch)
                prev = ch
            }
        }
    }
}
