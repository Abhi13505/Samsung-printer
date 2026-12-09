package com.example.network

import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.Locale

/**
 * Pure-Kotlin RFC 6762 / RFC 6763 mDNS/Bonjour responder tailored for Apple AirPrint,
 * Mopria, Android Print, macOS, Linux, and Windows printer auto-discovery.
 *
 * Unlike Android's platform [android.net.nsd.NsdManager] (which rejects 4-label DNS-SD
 * subtypes like `_universal._sub._ipp._tcp.` on Android < 15 and often drops AirPrint
 * subtype PTR queries on OEM ROMs), this responder joins `224.0.0.251:5353` directly on
 * the active Wi-Fi interface and authoritatively answers:
 * - `PTR _services._dns-sd._udp.local.`
 * - `PTR _universal._sub._ipp._tcp.local.` (required by iOS AirPrint)
 * - `PTR _ipp._tcp.local.` (standard IPP / Mopria / Android / CUPS)
 * - `SRV`, `TXT` (with mandatory `image/urf` + `URF=` AirPrint keys), and `A` records
 */
class AirPrintMdnsResponder {

    companion object {
        const val MDNS_GROUP_IPV4 = "224.0.0.251"
        const val MDNS_PORT = 5353

        const val TYPE_A = 1
        const val TYPE_PTR = 12
        const val TYPE_TXT = 16
        const val TYPE_SRV = 33
        const val TYPE_ANY = 255

        const val CLASS_IN = 0x0001
        const val CLASS_IN_CACHE_FLUSH = 0x8001

        const val TTL_HOST_SRV = 120
        const val TTL_PTR_TXT = 4500
        const val TTL_LEGACY_UNICAST = 10

        val SERVICES_ENUM_LABELS = listOf("_services", "_dns-sd", "_udp", "local")
        val IPP_TYPE_LABELS = listOf("_ipp", "_tcp", "local")
        val AIRPRINT_SUBTYPE_LABELS = listOf("_universal", "_sub", "_ipp", "_tcp", "local")
    }

    data class ServiceConfig(
        val instanceName: String,
        val printerModel: String,
        val port: Int,
        val printerUuid: String,
        val ipv4Address: Inet4Address,
        val networkInterface: NetworkInterface?
    ) {
        val cleanInstance: String = instanceName.trim().take(60).ifBlank { "Samsung SCX-3200" }
        val cleanModel: String = printerModel.trim().take(60).ifBlank { "Samsung SCX-3200" }
        val hostLabel: String = buildHostLabel(printerUuid)
        val hostLabels: List<String> = listOf(hostLabel, "local")
        val instanceLabels: List<String> = listOf(cleanInstance, "_ipp", "_tcp", "local")
        val ipv4Bytes: ByteArray = ipv4Address.address
        val hostIpString: String = ipv4Address.hostAddress ?: "127.0.0.1"

        val txtRecords: List<String> = listOf(
            "txtvers=1",
            "qtotal=1",
            "rp=ipp/print",
            "ty=$cleanModel",
            "product=($cleanModel)",
            "pdl=application/pdf,image/urf,image/pwg-raster,image/jpeg,image/png",
            "URF=V1.4,W8,SRGB24,CP1,RS300-600,DM1",
            "Color=F",
            "Duplex=F",
            "PaperMax=legal-A4",
            "kind=document,photo",
            "air=none",
            "priority=1",
            "UUID=${printerUuid.removePrefix("urn:uuid:")}",
            "note=USB OTG Wi-Fi Print Bridge",
            "adminurl=http://$hostIpString:$port/"
        )

        companion object {
            fun buildHostLabel(uuid: String): String {
                val hex = uuid.removePrefix("urn:uuid:")
                    .replace("-", "")
                    .lowercase(Locale.US)
                    .filter { it in 'a'..'z' || it in '0'..'9' }
                    .take(8)
                    .ifEmpty { "bridge01" }
                return "scxprint-$hex"
            }
        }
    }

    data class DnsQuestion(
        val labels: List<String>,
        val qtype: Int,
        val qclass: Int,
        val unicastRequested: Boolean
    ) {
        val normalizedName: String = labels.joinToString(".") { it.lowercase(Locale.US) }
    }

    data class ParsedQuery(
        val transactionId: Int,
        val isQuery: Boolean,
        val questions: List<DnsQuestion>
    )

    private data class DnsRecord(
        val nameLabels: List<String>,
        val type: Int,
        val clazz: Int,
        val ttl: Int,
        val rdata: ByteArray
    )

    @Volatile
    private var running = false
    private var socket: MulticastSocket? = null
    private var listenerThread: Thread? = null
    private var announceThread: Thread? = null
    @Volatile
    private var currentConfig: ServiceConfig? = null

    val isRunning: Boolean
        get() = running

    /**
     * Starts the mDNS responder on UDP `224.0.0.251:5353` for [config].
     * @return `true` if the multicast socket bound cleanly and announcements started.
     */
    @Synchronized
    fun start(config: ServiceConfig): Boolean {
        stop()
        return try {
            val groupAddr = InetAddress.getByName(MDNS_GROUP_IPV4)
            val mSocket = MulticastSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(MDNS_PORT))
                timeToLive = 255
                soTimeout = 1500
                loopbackMode = false
            }

            val iface = config.networkInterface
            if (iface != null) {
                runCatching {
                    mSocket.networkInterface = iface
                    mSocket.joinGroup(InetSocketAddress(groupAddr, MDNS_PORT), iface)
                }.onFailure {
                    @Suppress("DEPRECATION")
                    mSocket.joinGroup(groupAddr)
                }
            } else {
                @Suppress("DEPRECATION")
                mSocket.joinGroup(groupAddr)
            }

            currentConfig = config
            socket = mSocket
            running = true

            // Listener thread answering AirPrint / IPP / DNS-SD queries
            listenerThread = Thread({
                runReceiveLoop(mSocket, groupAddr)
            }, "AirPrintMdnsListener").apply {
                isDaemon = true
                start()
            }

            // Unsolicited RFC 6762 startup bursts (0s, 1s, 3s) + periodic refresh (45s)
            announceThread = Thread({
                runAnnounceLoop(mSocket, groupAddr)
            }, "AirPrintMdnsAnnouncer").apply {
                isDaemon = true
                start()
            }

            true
        } catch (_: Throwable) {
            stop()
            false
        }
    }

    @Synchronized
    fun stop() {
        val wasRunning = running
        running = false
        val activeSocket = socket
        val cfg = currentConfig
        if (wasRunning && activeSocket != null && cfg != null) {
            runCatching {
                val goodbye = buildFullAnnouncementPacket(cfg, goodbye = true)
                val groupAddr = InetAddress.getByName(MDNS_GROUP_IPV4)
                activeSocket.send(DatagramPacket(goodbye, goodbye.size, groupAddr, MDNS_PORT))
            }
        }
        runCatching { activeSocket?.close() }
        socket = null
        currentConfig = null
        listenerThread?.interrupt()
        announceThread?.interrupt()
        listenerThread = null
        announceThread = null
    }

    private fun runAnnounceLoop(mSocket: MulticastSocket, groupAddr: InetAddress) {
        val delaysMs = longArrayOf(0L, 1_000L, 2_000L)
        for (delayMs in delaysMs) {
            if (!running) return
            if (delayMs > 0L) {
                try {
                    Thread.sleep(delayMs)
                } catch (_: InterruptedException) {
                    return
                }
            }
            sendAnnouncement(mSocket, groupAddr)
        }
        while (running) {
            try {
                Thread.sleep(45_000L)
            } catch (_: InterruptedException) {
                return
            }
            if (!running) return
            sendAnnouncement(mSocket, groupAddr)
        }
    }

    private fun sendAnnouncement(mSocket: MulticastSocket, groupAddr: InetAddress) {
        val cfg = currentConfig ?: return
        runCatching {
            val payload = buildFullAnnouncementPacket(cfg, goodbye = false)
            mSocket.send(DatagramPacket(payload, payload.size, groupAddr, MDNS_PORT))
        }
    }

    private fun runReceiveLoop(mSocket: MulticastSocket, groupAddr: InetAddress) {
        val buf = ByteArray(4096)
        while (running && !mSocket.isClosed) {
            try {
                val packet = DatagramPacket(buf, buf.size)
                mSocket.receive(packet)
                val cfg = currentConfig ?: continue
                if (packet.length < 12) continue

                val parsed = parseDnsQuery(packet.data, packet.offset, packet.length) ?: continue
                if (!parsed.isQuery || parsed.questions.isEmpty()) continue

                val isLegacyUnicast = packet.port != MDNS_PORT
                val responseBytes = buildResponseForQuery(
                    config = cfg,
                    query = parsed,
                    legacyUnicast = isLegacyUnicast
                ) ?: continue

                if (isLegacyUnicast) {
                    runCatching {
                        mSocket.send(
                            DatagramPacket(responseBytes, responseBytes.size, packet.address, packet.port)
                        )
                    }
                } else {
                    val wantsUnicast = parsed.questions.any { it.unicastRequested }
                    if (wantsUnicast) {
                        runCatching {
                            mSocket.send(
                                DatagramPacket(responseBytes, responseBytes.size, packet.address, packet.port)
                            )
                        }
                    }
                    runCatching {
                        mSocket.send(
                            DatagramPacket(responseBytes, responseBytes.size, groupAddr, MDNS_PORT)
                        )
                    }
                }
            } catch (_: SocketTimeoutException) {
                // Normal loop timeout to check `running` flag
            } catch (_: SocketException) {
                break
            } catch (_: Throwable) {
                // Ignore malformed packets on the LAN
            }
        }
    }

    // -------------------------------------------------------------------------
    // Pure-Kotlin RFC 6762 / RFC 6763 DNS Packet Parsing & Building (Testable)
    // -------------------------------------------------------------------------

    internal fun parseDnsQuery(data: ByteArray, offset: Int = 0, length: Int = data.size): ParsedQuery? {
        if (length < 12 || offset + length > data.size) return null
        val txId = readUint16(data, offset)
        val flags = readUint16(data, offset + 2)
        val isQuery = (flags and 0x8000) == 0
        val qdCount = readUint16(data, offset + 4)
        if (!isQuery || qdCount == 0 || qdCount > 64) {
            return ParsedQuery(txId, isQuery, emptyList())
        }

        val end = offset + length
        var pos = offset + 12
        val questions = ArrayList<DnsQuestion>(qdCount)

        for (i in 0 until qdCount) {
            val (labels, nextPos) = readDnsName(data, offset, end, pos) ?: break
            pos = nextPos
            if (pos + 4 > end) break
            val qtype = readUint16(data, pos)
            val rawClass = readUint16(data, pos + 2)
            pos += 4
            val unicastRequested = (rawClass and 0x8000) != 0
            val qclass = rawClass and 0x7FFF
            questions.add(DnsQuestion(labels, qtype, qclass, unicastRequested))
        }

        return ParsedQuery(txId, isQuery, questions)
    }

    internal fun buildResponseForQuery(
        config: ServiceConfig,
        query: ParsedQuery,
        legacyUnicast: Boolean = false
    ): ByteArray? {
        val servicesName = SERVICES_ENUM_LABELS.joinToString(".")
        val ippName = IPP_TYPE_LABELS.joinToString(".")
        val airprintName = AIRPRINT_SUBTYPE_LABELS.joinToString(".")
        val instanceName = config.instanceLabels.joinToString(".") { it.lowercase(Locale.US) }
        val hostName = config.hostLabels.joinToString(".") { it.lowercase(Locale.US) }

        val answers = LinkedHashMap<String, DnsRecord>()
        val additionals = LinkedHashMap<String, DnsRecord>()
        val matchedQuestions = mutableListOf<DnsQuestion>()

        val uniqueClass = if (legacyUnicast) CLASS_IN else CLASS_IN_CACHE_FLUSH
        val hostTtl = if (legacyUnicast) TTL_LEGACY_UNICAST else TTL_HOST_SRV
        val serviceTtl = if (legacyUnicast) TTL_LEGACY_UNICAST else TTL_PTR_TXT

        fun ptrServicesIpp() = DnsRecord(
            SERVICES_ENUM_LABELS, TYPE_PTR, CLASS_IN, serviceTtl, encodeDnsName(IPP_TYPE_LABELS)
        )
        fun ptrServicesAirPrint() = DnsRecord(
            SERVICES_ENUM_LABELS, TYPE_PTR, CLASS_IN, serviceTtl, encodeDnsName(AIRPRINT_SUBTYPE_LABELS)
        )
        fun ptrIpp() = DnsRecord(
            IPP_TYPE_LABELS, TYPE_PTR, CLASS_IN, serviceTtl, encodeDnsName(config.instanceLabels)
        )
        fun ptrAirPrint() = DnsRecord(
            AIRPRINT_SUBTYPE_LABELS, TYPE_PTR, CLASS_IN, serviceTtl, encodeDnsName(config.instanceLabels)
        )
        fun srvRec() = DnsRecord(
            config.instanceLabels, TYPE_SRV, uniqueClass, hostTtl, encodeSrvRdata(config.port, config.hostLabels)
        )
        fun txtRec() = DnsRecord(
            config.instanceLabels, TYPE_TXT, uniqueClass, serviceTtl, encodeTxtRdata(config.txtRecords)
        )
        fun aRec() = DnsRecord(
            config.hostLabels, TYPE_A, uniqueClass, hostTtl, config.ipv4Bytes
        )

        for (q in query.questions) {
            if (q.qclass != CLASS_IN && q.qclass != TYPE_ANY) continue
            val qn = q.normalizedName
            val qt = q.qtype

            when {
                qn == servicesName && (qt == TYPE_PTR || qt == TYPE_ANY) -> {
                    matchedQuestions.add(q)
                    answers["ptr:svc:ipp"] = ptrServicesIpp()
                    answers["ptr:svc:airprint"] = ptrServicesAirPrint()
                }

                qn == airprintName && (qt == TYPE_PTR || qt == TYPE_ANY) -> {
                    matchedQuestions.add(q)
                    answers["ptr:airprint"] = ptrAirPrint()
                    answers["ptr:ipp"] = ptrIpp()
                    additionals["srv"] = srvRec()
                    additionals["txt"] = txtRec()
                    additionals["a"] = aRec()
                }

                qn == ippName && (qt == TYPE_PTR || qt == TYPE_ANY) -> {
                    matchedQuestions.add(q)
                    answers["ptr:ipp"] = ptrIpp()
                    answers["ptr:airprint"] = ptrAirPrint()
                    additionals["srv"] = srvRec()
                    additionals["txt"] = txtRec()
                    additionals["a"] = aRec()
                }

                qn == instanceName -> {
                    when (qt) {
                        TYPE_SRV -> {
                            matchedQuestions.add(q)
                            answers["srv"] = srvRec()
                            additionals["txt"] = txtRec()
                            additionals["a"] = aRec()
                        }

                        TYPE_TXT -> {
                            matchedQuestions.add(q)
                            answers["txt"] = txtRec()
                            additionals["srv"] = srvRec()
                            additionals["a"] = aRec()
                        }

                        TYPE_ANY -> {
                            matchedQuestions.add(q)
                            answers["srv"] = srvRec()
                            answers["txt"] = txtRec()
                            additionals["a"] = aRec()
                        }
                    }
                }

                qn == hostName && (qt == TYPE_A || qt == TYPE_ANY) -> {
                    matchedQuestions.add(q)
                    answers["a"] = aRec()
                }
            }
        }

        if (answers.isEmpty()) return null

        // Do not duplicate records in Additional that are already in Answer
        for (key in answers.keys) {
            additionals.remove(key)
        }

        return encodeDnsResponsePacket(
            transactionId = if (legacyUnicast) query.transactionId else 0,
            questions = if (legacyUnicast) matchedQuestions else emptyList(),
            answers = answers.values.toList(),
            additionals = additionals.values.toList()
        )
    }

    internal fun buildFullAnnouncementPacket(
        config: ServiceConfig,
        goodbye: Boolean = false
    ): ByteArray {
        val hostTtl = if (goodbye) 0 else TTL_HOST_SRV
        val serviceTtl = if (goodbye) 0 else TTL_PTR_TXT

        val answers = listOf(
            DnsRecord(SERVICES_ENUM_LABELS, TYPE_PTR, CLASS_IN, serviceTtl, encodeDnsName(IPP_TYPE_LABELS)),
            DnsRecord(SERVICES_ENUM_LABELS, TYPE_PTR, CLASS_IN, serviceTtl, encodeDnsName(AIRPRINT_SUBTYPE_LABELS)),
            DnsRecord(IPP_TYPE_LABELS, TYPE_PTR, CLASS_IN, serviceTtl, encodeDnsName(config.instanceLabels)),
            DnsRecord(AIRPRINT_SUBTYPE_LABELS, TYPE_PTR, CLASS_IN, serviceTtl, encodeDnsName(config.instanceLabels))
        )
        val additionals = listOf(
            DnsRecord(config.instanceLabels, TYPE_SRV, CLASS_IN_CACHE_FLUSH, hostTtl, encodeSrvRdata(config.port, config.hostLabels)),
            DnsRecord(config.instanceLabels, TYPE_TXT, CLASS_IN_CACHE_FLUSH, serviceTtl, encodeTxtRdata(config.txtRecords)),
            DnsRecord(config.hostLabels, TYPE_A, CLASS_IN_CACHE_FLUSH, hostTtl, config.ipv4Bytes)
        )

        return encodeDnsResponsePacket(
            transactionId = 0,
            questions = emptyList(),
            answers = answers,
            additionals = additionals
        )
    }

    private fun encodeDnsResponsePacket(
        transactionId: Int,
        questions: List<DnsQuestion>,
        answers: List<DnsRecord>,
        additionals: List<DnsRecord>
    ): ByteArray {
        val out = ByteArrayOutputStream(768)
        writeUint16(out, transactionId)
        writeUint16(out, 0x8400) // QR=1 (response), AA=1 (authoritative)
        writeUint16(out, questions.size)
        writeUint16(out, answers.size)
        writeUint16(out, 0) // NSCOUNT
        writeUint16(out, additionals.size)

        for (q in questions) {
            out.write(encodeDnsName(q.labels))
            writeUint16(out, q.qtype)
            writeUint16(out, q.qclass)
        }
        for (rr in answers) {
            writeRecord(out, rr)
        }
        for (rr in additionals) {
            writeRecord(out, rr)
        }
        return out.toByteArray()
    }

    private fun writeRecord(out: ByteArrayOutputStream, rr: DnsRecord) {
        out.write(encodeDnsName(rr.nameLabels))
        writeUint16(out, rr.type)
        writeUint16(out, rr.clazz)
        writeUint32(out, rr.ttl)
        writeUint16(out, rr.rdata.size)
        out.write(rr.rdata)
    }

    internal fun encodeDnsName(labels: List<String>): ByteArray {
        val out = ByteArrayOutputStream(64)
        for (label in labels) {
            val bytes = label.toByteArray(Charsets.UTF_8)
            val len = bytes.size.coerceAtMost(63)
            out.write(len)
            out.write(bytes, 0, len)
        }
        out.write(0)
        return out.toByteArray()
    }

    private fun encodeSrvRdata(port: Int, targetLabels: List<String>): ByteArray {
        val out = ByteArrayOutputStream(64)
        writeUint16(out, 0) // priority
        writeUint16(out, 0) // weight
        writeUint16(out, port)
        out.write(encodeDnsName(targetLabels))
        return out.toByteArray()
    }

    private fun encodeTxtRdata(entries: List<String>): ByteArray {
        val out = ByteArrayOutputStream(256)
        for (entry in entries) {
            val bytes = entry.toByteArray(Charsets.UTF_8)
            val len = bytes.size.coerceAtMost(255)
            out.write(len)
            out.write(bytes, 0, len)
        }
        if (out.size() == 0) {
            out.write(0)
        }
        return out.toByteArray()
    }

    private fun readDnsName(
        data: ByteArray,
        packetStart: Int,
        packetEnd: Int,
        startPos: Int
    ): Pair<List<String>, Int>? {
        val labels = mutableListOf<String>()
        var pos = startPos
        var nextPosAfterName = -1
        var jumps = 0

        while (pos < packetEnd) {
            val len = data[pos].toInt() and 0xFF
            if (len == 0) {
                if (nextPosAfterName == -1) nextPosAfterName = pos + 1
                return labels to nextPosAfterName
            }
            if ((len and 0xC0) == 0xC0) {
                if (pos + 1 >= packetEnd) return null
                val ptr = ((len and 0x3F) shl 8) or (data[pos + 1].toInt() and 0xFF)
                if (nextPosAfterName == -1) nextPosAfterName = pos + 2
                val target = packetStart + ptr
                if (target < packetStart || target >= packetEnd || ++jumps > 16) return null
                pos = target
            } else {
                pos++
                if (pos + len > packetEnd) return null
                labels.add(String(data, pos, len, Charsets.UTF_8))
                pos += len
            }
        }
        return null
    }

    private fun readUint16(data: ByteArray, pos: Int): Int {
        return ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF)
    }

    private fun writeUint16(out: ByteArrayOutputStream, value: Int) {
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    private fun writeUint32(out: ByteArrayOutputStream, value: Int) {
        out.write((value ushr 24) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }
}
