package com.copi.protocol

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The frame or JSON body violates the copi wire protocol. */
public class ProtocolException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * Wire format: `[4-byte big-endian length][JSON body]`, length in 1..=[MAX_FRAME_LENGTH].
 *
 * The JSON is serde's default externally-tagged enum encoding, which is not what
 * kotlinx.serialization does by default, so it is mapped by hand over a [JsonElement] tree:
 * `{"content":{"Text":"hi"},"timestamp":1766400000,"client_id":null}`.
 */
public object ClipboardCodec {
    /** Same bound as `read_message` in the Rust server. */
    public const val MAX_FRAME_LENGTH: Int = 10_000_000

    private const val U32_MAX = 0xFFFF_FFFFL

    /** Frame [message]: length prefix followed by the JSON body. */
    public fun encode(message: ClipboardMessage): ByteArray {
        val body = encodeBody(message)
        if (body.size > MAX_FRAME_LENGTH) {
            throw ProtocolException("Message body is ${body.size} bytes, max is $MAX_FRAME_LENGTH")
        }
        return ByteBuffer.allocate(4 + body.size).putInt(body.size).put(body).array()
    }

    public fun writeMessage(output: OutputStream, message: ClipboardMessage) {
        output.write(encode(message))
        output.flush()
    }

    /**
     * Read exactly one frame. Blocks until it is complete.
     *
     * @throws EOFException the stream ended before the frame was complete
     * @throws ProtocolException the length is 0 or above [MAX_FRAME_LENGTH], or the body is not a valid message
     */
    public fun readMessage(input: InputStream): ClipboardMessage {
        val prefix = readExactly(input, 4, "length prefix")
        val length = ByteBuffer.wrap(prefix).getInt().toLong() and U32_MAX
        if (length == 0L || length > MAX_FRAME_LENGTH) {
            throw ProtocolException("Invalid message length: $length")
        }
        return decodeBody(readExactly(input, length.toInt(), "message body"))
    }

    /** JSON body only, without the length prefix. */
    public fun encodeBody(message: ClipboardMessage): ByteArray {
        require(message.timestamp >= 0) { "timestamp must be non-negative (u64 on the wire)" }
        val json = buildJsonObject {
            put("content", contentToJson(message.content))
            put("timestamp", message.timestamp)
            put("client_id", message.clientId) // null -> JSON null, as serde does for Option::None
        }
        return json.toString().toByteArray(Charsets.UTF_8)
    }

    /** Parse a JSON body (no length prefix). Unknown fields are ignored, as serde does. */
    public fun decodeBody(body: ByteArray): ClipboardMessage {
        val root = try {
            Json.parseToJsonElement(strictUtf8(body))
        } catch (e: IllegalArgumentException) { // SerializationException is an IllegalArgumentException
            throw ProtocolException("Invalid JSON: ${e.message}", e)
        } catch (e: CharacterCodingException) {
            throw ProtocolException("Body is not valid UTF-8", e)
        }
        val obj = root as? JsonObject ?: throw ProtocolException("Message must be a JSON object")
        return ClipboardMessage(
            content = contentFromJson(obj.require("content")),
            timestamp = timestampFrom(obj.require("timestamp")),
            clientId = clientIdFrom(obj["client_id"]),
        )
    }

    private fun contentToJson(content: ClipboardContent): JsonElement = buildJsonObject {
        when (content) {
            is ClipboardContent.Text -> put("Text", content.text)
            is ClipboardContent.Image -> {
                require(content.width >= 0 && content.height >= 0) { "image size must be non-negative" }
                put("Image", buildJsonObject {
                    put("data", content.data)
                    put("width", content.width)
                    put("height", content.height)
                })
            }
            is ClipboardContent.Html -> put("Html", buildJsonObject {
                put("html", content.html)
                put("text", content.text)
            })
        }
    }

    private fun contentFromJson(element: JsonElement): ClipboardContent {
        val obj = element as? JsonObject ?: throw ProtocolException("'content' must be an object")
        if (obj.size != 1) throw ProtocolException("'content' must have exactly one variant, found ${obj.keys}")
        val (tag, value) = obj.entries.single()
        return when (tag) {
            "Text" -> ClipboardContent.Text(stringFrom(value, "Text"))
            "Image" -> {
                val image = value as? JsonObject ?: throw ProtocolException("'Image' must be an object")
                ClipboardContent.Image(
                    data = stringFrom(image.require("data"), "Image.data"),
                    width = dimensionFrom(image.require("width"), "Image.width"),
                    height = dimensionFrom(image.require("height"), "Image.height"),
                )
            }
            "Html" -> {
                val html = value as? JsonObject ?: throw ProtocolException("'Html' must be an object")
                ClipboardContent.Html(
                    html = stringFrom(html.require("html"), "Html.html"),
                    text = html["text"]?.let { stringFrom(it, "Html.text") } ?: "", // #[serde(default)]
                )
            }
            else -> throw ProtocolException("Unknown content variant: $tag")
        }
    }

    private fun timestampFrom(element: JsonElement): Long =
        integerFrom(element, "timestamp") ?: throw ProtocolException("'timestamp' must be a non-negative integer")

    private fun dimensionFrom(element: JsonElement, name: String): Int =
        integerFrom(element, name)?.takeIf { it <= Int.MAX_VALUE }?.toInt()
            ?: throw ProtocolException("'$name' must be an integer between 0 and ${Int.MAX_VALUE}")

    private fun clientIdFrom(element: JsonElement?): String? = when (element) {
        null, JsonNull -> null // #[serde(default)] Option<String>
        else -> stringFrom(element, "client_id")
    }

    /** A JSON number without fraction or exponent that fits a non-negative [Long]; otherwise null. */
    private fun integerFrom(element: JsonElement, name: String): Long? {
        val primitive = element as? JsonPrimitive ?: throw ProtocolException("'$name' must be a number")
        if (primitive.isString || primitive is JsonNull) throw ProtocolException("'$name' must be a number")
        return primitive.content.toLongOrNull()?.takeIf { it >= 0 }
    }

    private fun stringFrom(element: JsonElement, name: String): String {
        val primitive = element as? JsonPrimitive
        if (primitive == null || primitive is JsonNull || !primitive.isString) {
            throw ProtocolException("'$name' must be a string")
        }
        return primitive.content
    }

    private fun JsonObject.require(key: String): JsonElement =
        this[key] ?: throw ProtocolException("Missing field '$key'")

    /** serde_json rejects invalid UTF-8; [String]'s constructor would silently substitute U+FFFD. */
    private fun strictUtf8(bytes: ByteArray): String =
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()

    /** Loops over partial reads; EOF anywhere before [length] bytes is an [EOFException]. */
    private fun readExactly(input: InputStream, length: Int, what: String): ByteArray {
        val buffer = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val n = input.read(buffer, offset, length - offset)
            if (n < 0) throw EOFException("Stream ended after $offset of $length bytes of $what")
            offset += n
        }
        return buffer
    }
}
