package com.example.network

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.InputStream

/**
 * Pure-Kotlin RFC 8010 / RFC 8011 binary Internet Printing Protocol (IPP 1.1 & 2.0)
 * request parser and response encoder.
 */
object IppCodec {

    // IPP Operation IDs
    const val OP_PRINT_JOB = 0x0002
    const val OP_VALIDATE_JOB = 0x0004
    const val OP_CREATE_JOB = 0x0005
    const val OP_SEND_DOCUMENT = 0x0006
    const val OP_CANCEL_JOB = 0x0008
    const val OP_GET_JOB_ATTRIBUTES = 0x0009
    const val OP_GET_JOBS = 0x000A
    const val OP_GET_PRINTER_ATTRIBUTES = 0x000B

    // IPP Status Codes
    const val STATUS_OK = 0x0000
    const val STATUS_OK_IGNORED_OR_SUBSTITUTED = 0x0001
    const val STATUS_CLIENT_ERROR_BAD_REQUEST = 0x0400
    const val STATUS_CLIENT_ERROR_NOT_POSSIBLE = 0x0404
    const val STATUS_CLIENT_ERROR_NOT_FOUND = 0x0406
    const val STATUS_CLIENT_ERROR_DOCUMENT_FORMAT_NOT_SUPPORTED = 0x040A
    const val STATUS_SERVER_ERROR_INTERNAL_ERROR = 0x0500
    const val STATUS_SERVER_ERROR_OPERATION_NOT_SUPPORTED = 0x0501
    const val STATUS_SERVER_ERROR_NOT_ACCEPTING_JOBS = 0x0506

    // Delimiter Tags
    const val TAG_OPERATION_ATTRIBUTES = 0x01
    const val TAG_JOB_ATTRIBUTES = 0x02
    const val TAG_END_OF_ATTRIBUTES = 0x03
    const val TAG_PRINTER_ATTRIBUTES = 0x04
    const val TAG_UNSUPPORTED_ATTRIBUTES = 0x05

    // Value Tags
    const val TAG_UNSUPPORTED = 0x10
    const val TAG_NO_VALUE = 0x13
    const val TAG_INTEGER = 0x21
    const val TAG_BOOLEAN = 0x22
    const val TAG_ENUM = 0x23
    const val TAG_OCTET_STRING = 0x30
    const val TAG_DATETIME = 0x31
    const val TAG_RESOLUTION = 0x32
    const val TAG_RANGE_OF_INTEGER = 0x33
    const val TAG_BEG_COLLECTION = 0x34
    const val TAG_TEXT_WITH_LANGUAGE = 0x35
    const val TAG_NAME_WITH_LANGUAGE = 0x36
    const val TAG_END_COLLECTION = 0x37
    const val TAG_TEXT_WITHOUT_LANGUAGE = 0x41
    const val TAG_NAME_WITHOUT_LANGUAGE = 0x42
    const val TAG_KEYWORD = 0x44
    const val TAG_URI = 0x45
    const val TAG_URI_SCHEME = 0x46
    const val TAG_CHARSET = 0x47
    const val TAG_NATURAL_LANGUAGE = 0x48
    const val TAG_MIME_MEDIA_TYPE = 0x49

    // IPP Printer State Enum (RFC 8011 §5.4.11)
    const val PRINTER_STATE_IDLE = 3
    const val PRINTER_STATE_PROCESSING = 4
    const val PRINTER_STATE_STOPPED = 5

    // IPP Job State Enum (RFC 8011 §5.3.7)
    const val JOB_STATE_PENDING = 3
    const val JOB_STATE_PROCESSING = 5
    const val JOB_STATE_CANCELED = 7
    const val JOB_STATE_ABORTED = 8
    const val JOB_STATE_COMPLETED = 9

    data class IppAttribute(
        val valueTag: Int,
        val name: String,
        val rawValue: ByteArray
    ) {
        fun asString(): String = String(rawValue, Charsets.UTF_8)

        fun asInt(): Int {
            if (rawValue.size < 4) return 0
            return ((rawValue[0].toInt() and 0xFF) shl 24) or
                ((rawValue[1].toInt() and 0xFF) shl 16) or
                ((rawValue[2].toInt() and 0xFF) shl 8) or
                (rawValue[3].toInt() and 0xFF)
        }

        fun asBoolean(): Boolean = rawValue.isNotEmpty() && rawValue[0].toInt() != 0

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is IppAttribute) return false
            return valueTag == other.valueTag &&
                name == other.name &&
                rawValue.contentEquals(other.rawValue)
        }

        override fun hashCode(): Int {
            var res = valueTag
            res = 31 * res + name.hashCode()
            res = 31 * res + rawValue.contentHashCode()
            return res
        }
    }

    data class IppAttributeGroup(
        val tag: Int,
        val attributes: List<IppAttribute>
    ) {
        fun firstString(name: String): String? =
            attributes.firstOrNull { it.name == name }?.asString()

        fun firstInt(name: String): Int? =
            attributes.firstOrNull { it.name == name }?.asInt()

        fun allStrings(name: String): List<String> =
            attributes.filter { it.name == name }.map { it.asString() }

        fun allInts(name: String): List<Int> =
            attributes.filter { it.name == name }.map { it.asInt() }

        fun firstBoolean(name: String): Boolean? =
            attributes.firstOrNull { it.name == name }?.asBoolean()
    }

    data class IppRequest(
        val versionMajor: Int,
        val versionMinor: Int,
        val operationId: Int,
        val requestId: Int,
        val groups: List<IppAttributeGroup>
    ) {
        val operationGroup: IppAttributeGroup?
            get() = groups.firstOrNull { it.tag == TAG_OPERATION_ATTRIBUTES }

        val jobGroup: IppAttributeGroup?
            get() = groups.firstOrNull { it.tag == TAG_JOB_ATTRIBUTES }

        fun findStringAttribute(name: String): String? =
            groups.firstNotNullOfOrNull { it.firstString(name) }

        fun findIntAttribute(name: String): Int? =
            groups.firstNotNullOfOrNull { it.firstInt(name) }

        fun findAllStrings(name: String): List<String> =
            groups.flatMap { it.allStrings(name) }
    }

    data class IppResponse(
        val versionMajor: Int,
        val versionMinor: Int,
        val statusCode: Int,
        val requestId: Int,
        val groups: List<IppAttributeGroup>
    ) {
        fun group(tag: Int): IppAttributeGroup? = groups.firstOrNull { it.tag == tag }
        fun groups(tag: Int): List<IppAttributeGroup> = groups.filter { it.tag == tag }
    }

    /**
     * Parses the binary IPP header and attribute groups from [input], stopping immediately
     * after the `END_OF_ATTRIBUTES` (0x03) marker so any trailing document payload remains
     * unread in [input] for zero-copy streaming to disk.
     */
    fun parseRequestHeader(input: InputStream): IppRequest {
        val data = DataInputStream(input)
        val versionMajor = data.readUnsignedByte()
        val versionMinor = data.readUnsignedByte()
        val operationId = data.readUnsignedShort()
        val requestId = data.readInt()
        val groups = parseAttributeGroups(data)
        return IppRequest(
            versionMajor = versionMajor,
            versionMinor = versionMinor,
            operationId = operationId,
            requestId = requestId,
            groups = groups
        )
    }

    /**
     * Convenience parser for in-memory IPP request packets (returns parsed request + trailing body bytes).
     */
    fun parseRequestBytes(bytes: ByteArray): Pair<IppRequest, ByteArray> {
        val bais = ByteArrayInputStream(bytes)
        val req = parseRequestHeader(bais)
        val remainder = bais.readBytes()
        return req to remainder
    }

    /**
     * Parses a binary IPP response packet (useful for unit tests and verification).
     */
    fun parseResponseBytes(bytes: ByteArray): IppResponse {
        val data = DataInputStream(ByteArrayInputStream(bytes))
        val versionMajor = data.readUnsignedByte()
        val versionMinor = data.readUnsignedByte()
        val statusCode = data.readUnsignedShort()
        val requestId = data.readInt()
        val groups = parseAttributeGroups(data)
        return IppResponse(
            versionMajor = versionMajor,
            versionMinor = versionMinor,
            statusCode = statusCode,
            requestId = requestId,
            groups = groups
        )
    }

    private fun parseAttributeGroups(data: DataInputStream): List<IppAttributeGroup> {
        val groups = mutableListOf<IppAttributeGroup>()
        var currentTag: Int? = null
        var currentAttrs = mutableListOf<IppAttribute>()
        var lastAttrName = ""

        while (true) {
            val tag = try {
                data.readUnsignedByte()
            } catch (_: EOFException) {
                break
            }

            if (tag == TAG_END_OF_ATTRIBUTES) {
                if (currentTag != null) {
                    groups.add(IppAttributeGroup(currentTag, currentAttrs.toList()))
                }
                break
            }

            if (tag <= 0x0F) {
                if (currentTag != null) {
                    groups.add(IppAttributeGroup(currentTag, currentAttrs.toList()))
                }
                currentTag = tag
                currentAttrs = mutableListOf()
                lastAttrName = ""
                continue
            }

            val nameLen = data.readUnsignedShort()
            val name = if (nameLen > 0) {
                val nameBytes = ByteArray(nameLen)
                data.readFully(nameBytes)
                String(nameBytes, Charsets.UTF_8).also { lastAttrName = it }
            } else {
                lastAttrName
            }

            val valLen = data.readUnsignedShort()
            val valBytes = ByteArray(valLen)
            if (valLen > 0) {
                data.readFully(valBytes)
            }
            if (currentTag != null) {
                currentAttrs.add(IppAttribute(tag, name, valBytes))
            }
        }
        return groups
    }

    /**
     * Serializes an IPP response using RFC 8010 binary encoding.
     */
    fun encodeResponse(
        versionMajor: Int,
        versionMinor: Int,
        statusCode: Int,
        requestId: Int,
        buildGroups: ResponseBuilder.() -> Unit
    ): ByteArray {
        val baos = ByteArrayOutputStream(1024)
        val out = DataOutputStream(baos)
        // Clamp response version cleanly to 1.1 or 2.0
        val maj = if (versionMajor == 1 || versionMajor == 2) versionMajor else 1
        val min = if (maj == 1) 1 else 0
        out.writeByte(maj)
        out.writeByte(min)
        out.writeShort(statusCode)
        out.writeInt(requestId)
        val builder = ResponseBuilder(out)
        builder.buildGroups()
        out.writeByte(TAG_END_OF_ATTRIBUTES)
        out.flush()
        return baos.toByteArray()
    }

    /**
     * Serializes an IPP request packet (used by unit tests and verification helpers).
     */
    fun encodeRequest(
        versionMajor: Int = 2,
        versionMinor: Int = 0,
        operationId: Int,
        requestId: Int,
        documentBytes: ByteArray = ByteArray(0),
        buildGroups: ResponseBuilder.() -> Unit
    ): ByteArray {
        val baos = ByteArrayOutputStream(512 + documentBytes.size)
        val out = DataOutputStream(baos)
        out.writeByte(versionMajor)
        out.writeByte(versionMinor)
        out.writeShort(operationId)
        out.writeInt(requestId)
        ResponseBuilder(out).buildGroups()
        out.writeByte(TAG_END_OF_ATTRIBUTES)
        if (documentBytes.isNotEmpty()) {
            out.write(documentBytes)
        }
        out.flush()
        return baos.toByteArray()
    }

    class ResponseBuilder(private val out: DataOutputStream) {

        fun group(delimiterTag: Int, block: GroupBuilder.() -> Unit) {
            out.writeByte(delimiterTag)
            GroupBuilder(out).block()
        }
    }

    class GroupBuilder(private val out: DataOutputStream) {

        fun charset(name: String, value: String) = writeString(TAG_CHARSET, name, value)
        fun naturalLanguage(name: String, value: String) = writeString(TAG_NATURAL_LANGUAGE, name, value)
        fun uri(name: String, value: String) = writeString(TAG_URI, name, value)
        fun keyword(name: String, value: String) = writeString(TAG_KEYWORD, name, value)
        fun keywords(name: String, values: List<String>) = writeStrings(TAG_KEYWORD, name, values)
        fun text(name: String, value: String) = writeString(TAG_TEXT_WITHOUT_LANGUAGE, name, value)
        fun name(name: String, value: String) = writeString(TAG_NAME_WITHOUT_LANGUAGE, name, value)
        fun mimeType(name: String, value: String) = writeString(TAG_MIME_MEDIA_TYPE, name, value)
        fun mimeTypes(name: String, values: List<String>) = writeStrings(TAG_MIME_MEDIA_TYPE, name, values)

        fun boolean(name: String, value: Boolean) {
            writeName(TAG_BOOLEAN, name)
            out.writeShort(1)
            out.writeByte(if (value) 1 else 0)
        }

        fun integer(name: String, value: Int) {
            writeName(TAG_INTEGER, name)
            out.writeShort(4)
            out.writeInt(value)
        }

        fun enumValue(name: String, value: Int) {
            writeName(TAG_ENUM, name)
            out.writeShort(4)
            out.writeInt(value)
        }

        fun enumValues(name: String, values: List<Int>) {
            values.forEachIndexed { idx, v ->
                writeName(TAG_ENUM, if (idx == 0) name else "")
                out.writeShort(4)
                out.writeInt(v)
            }
        }

        fun rangeOfInteger(name: String, lower: Int, upper: Int) {
            writeName(TAG_RANGE_OF_INTEGER, name)
            out.writeShort(8)
            out.writeInt(lower)
            out.writeInt(upper)
        }

        fun resolution(name: String, xDpi: Int, yDpi: Int) {
            writeName(TAG_RESOLUTION, name)
            out.writeShort(9)
            out.writeInt(xDpi)
            out.writeInt(yDpi)
            out.writeByte(3) // 3 = dots per inch (RFC 8010)
        }

        fun resolutions(name: String, pairs: List<Pair<Int, Int>>) {
            pairs.forEachIndexed { idx, (x, y) ->
                writeName(TAG_RESOLUTION, if (idx == 0) name else "")
                out.writeShort(9)
                out.writeInt(x)
                out.writeInt(y)
                out.writeByte(3)
            }
        }

        private fun writeStrings(tag: Int, name: String, values: List<String>) {
            values.forEachIndexed { idx, v ->
                writeString(tag, if (idx == 0) name else "", v)
            }
        }

        private fun writeString(tag: Int, name: String, value: String) {
            val valBytes = value.toByteArray(Charsets.UTF_8)
            writeName(tag, name)
            out.writeShort(valBytes.size)
            out.write(valBytes)
        }

        private fun writeName(tag: Int, name: String) {
            val nameBytes = name.toByteArray(Charsets.UTF_8)
            out.writeByte(tag)
            out.writeShort(nameBytes.size)
            if (nameBytes.isNotEmpty()) {
                out.write(nameBytes)
            }
        }
    }
}
