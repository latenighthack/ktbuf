package com.latenighthack.ktbuf.wkt

import com.latenighthack.ktbuf.ProtobufDecodeOptions
import com.latenighthack.ktbuf.ProtobufInputStream
import com.latenighthack.ktbuf.ProtobufOutputStream
import com.latenighthack.ktbuf.ProtobufReader
import com.latenighthack.ktbuf.ProtobufWriter
import com.latenighthack.ktbuf.bytes.MutableLinkedByteArray
import com.latenighthack.ktbuf.proto.Codes

// Hand-written google.protobuf.Any, google.rpc.Status and google.rpc.ErrorInfo. :library has no
// code generation, so these mirror what protoc-gen-kt would emit (including unknownFields handling).

private const val ERROR_INFO_NAME = "google.rpc.ErrorInfo"

private fun <T> decodeWith(bytes: ByteArray, options: ProtobufDecodeOptions, read: (ProtobufReader) -> T): T =
    ProtobufInputStream(options).let { stream ->
        stream.addBytes(bytes)
        stream.read(read)
    }

private fun ByteArray?.sameContent(other: ByteArray?): Boolean =
    if (this == null) other == null else other != null && contentEquals(other)

/** google.protobuf.Any: [typeUrl] is field 1, [value] (the serialized message) is field 2. */
data class ProtoAny(
    val typeUrl: String = "",
    val value: ByteArray = ByteArray(0),
    val unknownFields: ByteArray? = null
) {
    fun encode(): ByteArray = ProtobufOutputStream.encode { writeTo(this) }

    fun writeTo(writer: ProtobufWriter) {
        if (typeUrl.isNotEmpty()) writer.encode(typeUrl, 1)
        if (value.isNotEmpty()) writer.encode(value, 2)
        unknownFields?.let { writer.encodeRaw(it) }
    }

    /** Decodes [bytes] as the message named by [typeUrl] when its last path segment is `google.rpc.ErrorInfo`, else null. */
    fun unpackErrorInfo(options: ProtobufDecodeOptions = ProtobufDecodeOptions.Default): ErrorInfo? =
        if (typeUrl.substringAfterLast('/') == ERROR_INFO_NAME) ErrorInfo.decode(value, options) else null

    override fun equals(other: Any?): Boolean =
        this === other || (other is ProtoAny && typeUrl == other.typeUrl && value.contentEquals(other.value) &&
            unknownFields.sameContent(other.unknownFields))

    override fun hashCode(): Int = 31 * (31 * typeUrl.hashCode() + value.contentHashCode()) + (unknownFields?.contentHashCode() ?: 0)

    companion object {
        fun decode(bytes: ByteArray, options: ProtobufDecodeOptions = ProtobufDecodeOptions.Default): ProtoAny =
            decodeWith(bytes, options, ::readFrom)

        fun readFrom(reader: ProtobufReader): ProtoAny {
            var typeUrl = ""
            var value = ByteArray(0)
            val unknown = MutableLinkedByteArray(32)
            var hasUnknown = false
            while (reader.nextField()) {
                when {
                    reader.currentFieldNumber == 1 && reader.currentWireType == 2U -> typeUrl = reader.readString()
                    reader.currentFieldNumber == 2 && reader.currentWireType == 2U -> value = reader.readBytes()
                    else -> { unknown.write(reader.skipField()); hasUnknown = true }
                }
            }
            return ProtoAny(typeUrl, value, if (hasUnknown) unknown.toByteArray() else null)
        }
    }
}

/** google.rpc.Status: [code] is field 1 (int32), [message] field 2, [details] field 3 (repeated Any). */
data class RpcStatus(
    val code: Int = 0,
    val message: String = "",
    val details: List<ProtoAny> = emptyList(),
    val unknownFields: ByteArray? = null
) {
    /** The matching [Codes] entry, or null when [code] is not a known gRPC code. */
    val codes: Codes? get() = Codes.entries.firstOrNull { it.value == code }

    fun encode(): ByteArray = ProtobufOutputStream.encode { writeTo(this) }

    fun writeTo(writer: ProtobufWriter) {
        if (code != 0) writer.encode(code, 1)
        if (message.isNotEmpty()) writer.encode(message, 2)
        for (detail in details) writer.encode(3) { detail.writeTo(this) }
        unknownFields?.let { writer.encodeRaw(it) }
    }

    /**
     * The first detail whose type URL names google.rpc.ErrorInfo, decoded; null when there is none.
     * A matching detail with a malformed payload throws, as [ErrorInfo.decode] does.
     */
    fun errorInfo(): ErrorInfo? {
        for (detail in details) detail.unpackErrorInfo()?.let { return it }
        return null
    }

    /** Every google.rpc.ErrorInfo detail, in order. */
    fun errorInfos(): List<ErrorInfo> = details.mapNotNull { it.unpackErrorInfo() }

    override fun equals(other: Any?): Boolean =
        this === other || (other is RpcStatus && code == other.code && message == other.message &&
            details == other.details && unknownFields.sameContent(other.unknownFields))

    override fun hashCode(): Int =
        31 * (31 * (31 * code + message.hashCode()) + details.hashCode()) + (unknownFields?.contentHashCode() ?: 0)

    companion object {
        fun decode(bytes: ByteArray, options: ProtobufDecodeOptions = ProtobufDecodeOptions.Default): RpcStatus =
            decodeWith(bytes, options, ::readFrom)

        fun readFrom(reader: ProtobufReader): RpcStatus {
            var code = 0
            var message = ""
            val details = mutableListOf<ProtoAny>()
            val unknown = MutableLinkedByteArray(32)
            var hasUnknown = false
            while (reader.nextField()) {
                when {
                    reader.currentFieldNumber == 1 && reader.currentWireType == 0U -> code = reader.readInt32()
                    reader.currentFieldNumber == 2 && reader.currentWireType == 2U -> message = reader.readString()
                    reader.currentFieldNumber == 3 && reader.currentWireType == 2U -> details.add(reader.readField { ProtoAny.readFrom(it) })
                    else -> { unknown.write(reader.skipField()); hasUnknown = true }
                }
            }
            return RpcStatus(code, message, details.toList(), if (hasUnknown) unknown.toByteArray() else null)
        }
    }
}

/**
 * google.rpc.ErrorInfo. [metadata] is always written sorted by key in UTF-8 byte order (equal to Unicode
 * code point order, unlike Kotlin's String ordering which compares UTF-16 units), because the bytes
 * travel in headers and must be reproducible.
 */
data class ErrorInfo(
    val reason: String = "",
    val domain: String = "",
    val metadata: Map<String, String> = emptyMap(),
    val unknownFields: ByteArray? = null
) {
    fun encode(): ByteArray = ProtobufOutputStream.encode { writeTo(this) }

    fun writeTo(writer: ProtobufWriter) {
        if (reason.isNotEmpty()) writer.encode(reason, 1)
        if (domain.isNotEmpty()) writer.encode(domain, 2)
        metadata.entries
            .map { it to it.key.encodeToByteArray() }
            .sortedWith { a, b -> compareUnsigned(a.second, b.second) }
            .forEach { (entry, _) ->
                writer.encode(3) {
                    encode(entry.key, 1)
                    encode(entry.value, 2)
                }
            }
        unknownFields?.let { writer.encodeRaw(it) }
    }

    /** Packs this message into an Any with type URL `type.googleapis.com/google.rpc.ErrorInfo`. */
    fun toAny(): ProtoAny = ProtoAny(TYPE_URL, encode())

    override fun equals(other: Any?): Boolean =
        this === other || (other is ErrorInfo && reason == other.reason && domain == other.domain &&
            metadata == other.metadata && unknownFields.sameContent(other.unknownFields))

    override fun hashCode(): Int =
        31 * (31 * (31 * reason.hashCode() + domain.hashCode()) + metadata.hashCode()) + (unknownFields?.contentHashCode() ?: 0)

    companion object {
        const val TYPE_URL = "type.googleapis.com/$ERROR_INFO_NAME"

        fun decode(bytes: ByteArray, options: ProtobufDecodeOptions = ProtobufDecodeOptions.Default): ErrorInfo =
            decodeWith(bytes, options, ::readFrom)

        fun readFrom(reader: ProtobufReader): ErrorInfo {
            var reason = ""
            var domain = ""
            val metadata = LinkedHashMap<String, String>()
            val unknown = MutableLinkedByteArray(32)
            var hasUnknown = false
            while (reader.nextField()) {
                when {
                    reader.currentFieldNumber == 1 && reader.currentWireType == 2U -> reason = reader.readString()
                    reader.currentFieldNumber == 2 && reader.currentWireType == 2U -> domain = reader.readString()
                    reader.currentFieldNumber == 3 && reader.currentWireType == 2U -> {
                        val entry = reader.readField { entryReader ->
                            var key = ""
                            var value = ""
                            while (entryReader.nextField()) {
                                when {
                                    entryReader.currentFieldNumber == 1 && entryReader.currentWireType == 2U -> key = entryReader.readString()
                                    entryReader.currentFieldNumber == 2 && entryReader.currentWireType == 2U -> value = entryReader.readString()
                                    else -> entryReader.skipField()
                                }
                            }
                            key to value
                        }
                        metadata[entry.first] = entry.second
                    }
                    else -> { unknown.write(reader.skipField()); hasUnknown = true }
                }
            }
            return ErrorInfo(reason, domain, metadata.toMap(), if (hasUnknown) unknown.toByteArray() else null)
        }
    }
}

private fun compareUnsigned(a: ByteArray, b: ByteArray): Int {
    val shared = minOf(a.size, b.size)
    for (i in 0 until shared) {
        val diff = (a[i].toInt() and 0xff) - (b[i].toInt() and 0xff)
        if (diff != 0) return diff
    }
    return a.size - b.size
}
