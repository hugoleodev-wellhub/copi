package com.copi.protocol

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.MissingFieldException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.encoding.CompositeDecoder
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonIgnoreUnknownKeys
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The frame or JSON body violates the copi wire protocol (or a message cannot be represented on the wire).
 *
 * Clipboard data must never reach a log through this exception, so it has no `cause` and its message is
 * built only from fixed text, names of known protocol fields and numbers (sizes, limits), never from
 * anything the peer sent: not the parser's own message (it quotes the input and echoes unknown key
 * names), not a value, not a key.
 */
public open class ProtocolException(message: String) : IOException(message)

/**
 * A message that cannot be sent because its body would exceed [ClipboardCodec.MAX_FRAME_LENGTH]. A
 * [ProtocolException] of its own so that a sender can tell "too large" (nothing the user can retry) from the
 * other reasons a message cannot be framed. Same rules for the message: fixed text and numbers only.
 */
public class MessageTooLargeException(message: String) : ProtocolException(message)

/**
 * Wire format: `[4-byte big-endian length][JSON body]`, length in 1..=[MAX_FRAME_LENGTH].
 *
 * The JSON is serde's default externally-tagged enum encoding, which is not what
 * kotlinx.serialization does by default, so encoding is built by hand over a [JsonElement] tree and
 * decoding goes through small typed DTOs (see [decodeBody]):
 * `{"content":{"Text":"hi"},"timestamp":1766400000,"client_id":null}`.
 *
 * Every failure a caller has to handle is an [IOException]: [ProtocolException] for anything wrong with
 * the data (this codec's own checks), [EOFException] for a stream that ends mid-frame, and whatever
 * the underlying stream itself throws.
 */
public object ClipboardCodec {
    /** Same bound as `read_message` in the Rust server. */
    public const val MAX_FRAME_LENGTH: Int = 10_000_000

    private const val U32_MAX = 0xFFFF_FFFFL

    /** Default flags only, spelled out: no leniency (quoted numbers, comments, ...), no null coercion. */
    private val json = Json {
        ignoreUnknownKeys = false // the DTOs opt in individually; `content` must stay strict
        coerceInputValues = false // `"text": null` must fail, not become ""
        isLenient = false
        explicitNulls = true
    }

    /**
     * Frame [message]: length prefix followed by the JSON body.
     *
     * @throws MessageTooLargeException the body would exceed [MAX_FRAME_LENGTH]
     * @throws ProtocolException [message] has a value the wire cannot carry (see [encodeBody])
     */
    public fun encode(message: ClipboardMessage): ByteArray {
        val body = encodeBody(message)
        if (body.size > MAX_FRAME_LENGTH) {
            throw MessageTooLargeException("Message body is ${body.size} bytes, max is $MAX_FRAME_LENGTH")
        }
        return ByteBuffer.allocate(4 + body.size).putInt(body.size).put(body).array()
    }

    /**
     * Write one frame and flush. The frame is built completely before the first byte is written, so a
     * [ProtocolException] means nothing was written.
     *
     * @throws ProtocolException as [encode]
     * @throws IOException raised by [output] itself
     */
    public fun writeMessage(output: OutputStream, message: ClipboardMessage) {
        output.write(encode(message))
        output.flush()
    }

    /**
     * Read exactly one frame. Blocks until it is complete.
     *
     * @throws EOFException the stream ended before the frame was complete
     * @throws ProtocolException the length is 0 or above [MAX_FRAME_LENGTH], or the body is not a valid message
     * @throws IOException raised by [input] itself (e.g. a socket reset or timeout)
     */
    public fun readMessage(input: InputStream): ClipboardMessage {
        val prefix = readExactly(input, 4, "length prefix")
        val length = ByteBuffer.wrap(prefix).getInt().toLong() and U32_MAX
        if (length == 0L || length > MAX_FRAME_LENGTH) {
            throw ProtocolException("Invalid message length: $length")
        }
        return decodeBody(readExactly(input, length.toInt(), "message body"))
    }

    /**
     * JSON body only, without the length prefix. Field order and escaping match `serde_json::to_vec`
     * byte for byte (checked by the golden tests). Unpaired UTF-16 surrogates in any string cannot be
     * represented in UTF-8: they are replaced by U+FFFD (serde cannot hold them in a Rust `String` either).
     *
     * Before anything is built, the payload strings are measured: every UTF-16 char takes at least one
     * byte in UTF-8, so a message whose strings alone are longer than [MAX_FRAME_LENGTH] chars cannot fit,
     * and is rejected without allocating the JSON tree or its UTF-8 copy (a huge share would otherwise run
     * the process out of memory instead of failing cleanly).
     *
     * @throws MessageTooLargeException the strings of [message] are already longer than [MAX_FRAME_LENGTH] chars
     * @throws ProtocolException the timestamp is negative (Rust `u64`) or an image dimension is outside 0..=4294967295 (Rust `u32`)
     */
    public fun encodeBody(message: ClipboardMessage): ByteArray {
        if (message.timestamp < 0) throw ProtocolException("timestamp must be non-negative (u64 on the wire)")
        val chars = payloadChars(message)
        if (chars > MAX_FRAME_LENGTH) {
            // A lower bound only (escaping and multi-byte chars make the real body bigger); fixed text and numbers.
            throw MessageTooLargeException("Message body is at least $chars bytes, max is $MAX_FRAME_LENGTH")
        }
        val root = buildJsonObject {
            put("content", contentToJson(message.content))
            put("timestamp", message.timestamp)
            put("client_id", message.clientId) // null -> JSON null, as serde does for Option::None
        }
        return replaceLoneSurrogates(root.toString()).toByteArray(Charsets.UTF_8)
    }

    /**
     * Parse a JSON body (no length prefix).
     *
     * Decoding is typed and streaming: fields this codec does not know (top level, inside `Image` and
     * `Html`) are skipped without allocating anything for their contents, so a hostile peer cannot make a
     * frame of at most [MAX_FRAME_LENGTH] bytes cost far more memory than its size. `content` itself is
     * strict: it must contain exactly one of `Text`, `Image`, `Html`, and no other key.
     *
     * Compared with serde_json, this decoder is more lenient in some corners and never stricter, except
     * where noted below:
     * - a duplicate key is accepted, the last value wins (serde rejects it), at the top level, inside
     *   `Image` and `Html`, and for a repeated top-level `content`. Only a repeated variant key inside
     *   `content` (`{"Text":"a","Text":"b"}`) is rejected, like any second or unknown key there;
     * - a missing comma between object members (`{"a":1 "b":2}`) is accepted at every object level (top
     *   level, `Image`, `Html`, and inside skipped objects), serde rejects it;
     * - the integer forms `01` and `-0` are accepted (serde rejects them); `+1`, `1.0`, `1e2`, a quoted
     *   `"1"` and `null` are rejected, as in serde;
     * - raw control characters inside strings are accepted, and so are lone-surrogate `\u` escapes (they
     *   decode to a lone surrogate in the [String], serde rejects them);
     * - the contents of a skipped (unknown) field are only checked for balanced brackets and
     *   quotes, not as full JSON, and may nest arbitrarily deep. Skipping uses no recursion, so depth
     *   cannot overflow the stack. (serde_json's behaviour for deeply nested skipped values is not
     *   claimed here.)
     *
     * Stricter than serde in exactly these ways (the values are not representable here):
     * - `timestamp` above [Long.MAX_VALUE] is rejected (serde accepts up to `u64::MAX`, 2^64-1, a date
     *   some 292 billion years away);
     * - nothing else is known to be stricter. Image `width`/`height` accept the full `u32` range.
     *
     * Also rejected: invalid UTF-8, trailing data after the object, `null`/string/float where a number is
     * expected, `null` for `text`, and a negative or out-of-range number.
     *
     * @throws ProtocolException for any invalid body; no other exception type escapes. Its message names
     *   the broken rule or known field and never quotes the input, and it has no cause (see
     *   [ProtocolException]).
     */
    public fun decodeBody(body: ByteArray): ClipboardMessage {
        val text = try {
            strictUtf8(body)
        } catch (e: CharacterCodingException) {
            throw ProtocolException("Body is not valid UTF-8") // no cause: its message is not ours to vouch for
        }
        val dto = try {
            json.decodeFromString(MessageDto.serializer(), text).also {
                // kotlinx accepts quoted (`"1"`) and exponent (`1e2`) forms for a Long; serde and this
                // codec's earlier tree decoder do not. A second pass over a body that already passed the
                // first (so every numeric field is known to be a scalar) re-reads just those fields as raw
                // JSON primitives, which is cheap and cannot be inflated, and checks their literal form.
                requireIntegerLiterals(json.decodeFromString(NumericShape.serializer(), text))
            }
        } catch (e: IllegalArgumentException) { // SerializationException is an IllegalArgumentException
            // kotlinx messages quote the whole input (line 2 is `JSON input: <frame>`) and echo unknown keys,
            // i.e. clipboard data, and so would a `cause`: neither is used. Only our own rejections, whose
            // text is fixed, and the names of missing protocol fields are passed on.
            throw ProtocolException(describe(e))
        }
        return ClipboardMessage(
            content = dto.content.value,
            timestamp = if (dto.timestamp >= 0) dto.timestamp else throw ProtocolException("'timestamp' must be non-negative"),
            clientId = dto.clientId,
        )
    }

    /** Message for a failed decode. Built from [Rejection]s and field names of this protocol only, see [ProtocolException]. */
    @OptIn(ExperimentalSerializationApi::class) // MissingFieldException.missingFields
    private fun describe(e: IllegalArgumentException): String = when (e) {
        is Rejection -> "Invalid message: ${e.message}"
        is MissingFieldException -> "Invalid message: missing required field(s) ${e.missingFields.joinToString(", ") { "'$it'" }}"
        else -> "Invalid message: malformed JSON, trailing data, wrong type for a field, unknown key in 'content', or number out of range"
    }

    /** A rule of this codec was broken. The message is fixed text plus known field names and numbers, never input. */
    private class Rejection(message: String) : SerializationException(message)

    private fun requireIntegerLiterals(shape: NumericShape) {
        val image = shape.content.image
        val numbers = listOf("timestamp" to shape.timestamp) +
            if (image != null) listOf("Image.width" to image.width, "Image.height" to image.height) else emptyList()
        for ((name, number) in numbers) {
            if (number is JsonNull || number.isString || number.content.toLongOrNull() == null) {
                throw Rejection("field '$name' must be an integer literal")
            }
        }
    }

    private fun contentToJson(content: ClipboardContent): JsonElement = buildJsonObject {
        when (content) {
            is ClipboardContent.Text -> put("Text", content.text)
            is ClipboardContent.Image -> {
                requireDimension(content.width, "Image.width")
                requireDimension(content.height, "Image.height")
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

    /** Total length, in UTF-16 chars, of every string [message] puts on the wire. A [Long]: two strings can add up past `Int.MAX_VALUE`. */
    private fun payloadChars(message: ClipboardMessage): Long {
        val content = when (val c = message.content) {
            is ClipboardContent.Text -> c.text.length.toLong()
            is ClipboardContent.Image -> c.data.length.toLong()
            is ClipboardContent.Html -> c.html.length.toLong() + c.text.length
        }
        return content + (message.clientId?.length ?: 0)
    }

    private fun requireDimension(value: Long, name: String) {
        if (value !in 0..U32_MAX) throw ProtocolException("'$name' must be between 0 and $U32_MAX, was $value")
    }

    /** Wire shape of a message. Unknown fields are skipped, never materialised. */
    @OptIn(ExperimentalSerializationApi::class)
    @JsonIgnoreUnknownKeys
    @Serializable
    private class MessageDto(
        val content: WireContent,
        val timestamp: Long,
        @SerialName("client_id") val clientId: String? = null, // #[serde(default)] Option<String>
    )

    @OptIn(ExperimentalSerializationApi::class)
    @JsonIgnoreUnknownKeys
    @Serializable
    private class ImageDto(val data: String, val width: Long, val height: Long)

    @OptIn(ExperimentalSerializationApi::class)
    @JsonIgnoreUnknownKeys
    @Serializable
    private class HtmlDto(val html: String, val text: String = "") // #[serde(default)]; null is rejected

    // Second-pass view of the numeric fields only; everything else is skipped. See decodeBody.
    @OptIn(ExperimentalSerializationApi::class)
    @JsonIgnoreUnknownKeys
    @Serializable
    private class NumericShape(val content: ContentShape, val timestamp: JsonPrimitive)

    @OptIn(ExperimentalSerializationApi::class)
    @JsonIgnoreUnknownKeys
    @Serializable
    private class ContentShape(@SerialName("Image") val image: ImageShape? = null)

    @OptIn(ExperimentalSerializationApi::class)
    @JsonIgnoreUnknownKeys
    @Serializable
    private class ImageShape(val width: JsonPrimitive, val height: JsonPrimitive)

    /** Decoded `content`. See [WireContentSerializer]. */
    @Serializable(with = WireContentSerializer::class)
    private class WireContent(val value: ClipboardContent)

    /**
     * Externally-tagged enum: an object with exactly one key naming the variant. Unknown keys are not
     * ignored here (this serializer's descriptor lacks the ignore-unknown-keys annotation), and a repeated
     * or additional key is rejected, as serde does for an enum.
     */
    private object WireContentSerializer : KSerializer<WireContent> {
        private const val TEXT = 0
        private const val IMAGE = 1
        private const val HTML = 2

        override val descriptor: SerialDescriptor = buildClassSerialDescriptor("com.copi.protocol.WireContent") {
            element("Text", String.serializer().descriptor, isOptional = true)
            element("Image", ImageDto.serializer().descriptor, isOptional = true)
            element("Html", HtmlDto.serializer().descriptor, isOptional = true)
        }

        override fun serialize(encoder: Encoder, value: WireContent): Unit =
            throw SerializationException("WireContent is decode-only; encoding is built by hand")

        override fun deserialize(decoder: Decoder): WireContent {
            val reader = decoder.beginStructure(descriptor)
            var content: ClipboardContent? = null
            while (true) {
                val index = reader.decodeElementIndex(descriptor)
                if (index == CompositeDecoder.DECODE_DONE) break
                if (content != null) throw Rejection("'content' must have exactly one variant")
                content = when (index) {
                    TEXT -> ClipboardContent.Text(reader.decodeStringElement(descriptor, TEXT))
                    IMAGE -> reader.decodeSerializableElement(descriptor, IMAGE, ImageDto.serializer()).let {
                        checkDimension(it.width, "Image.width")
                        checkDimension(it.height, "Image.height")
                        ClipboardContent.Image(it.data, it.width, it.height)
                    }
                    HTML -> reader.decodeSerializableElement(descriptor, HTML, HtmlDto.serializer())
                        .let { ClipboardContent.Html(it.html, it.text) }
                    else -> throw Rejection("unexpected content element index $index")
                }
            }
            reader.endStructure(descriptor)
            return WireContent(content ?: throw Rejection("'content' must have exactly one variant, found none"))
        }

        private fun checkDimension(value: Long, name: String) {
            if (value !in 0..U32_MAX) throw Rejection("field '$name' must be between 0 and $U32_MAX")
        }
    }

    /** serde_json rejects invalid UTF-8; [String]'s constructor would silently substitute U+FFFD. */
    private fun strictUtf8(bytes: ByteArray): String =
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()

    /** `toByteArray(UTF_8)` would turn an unpaired surrogate into `?` silently; make U+FFFD the deliberate choice. */
    private fun replaceLoneSurrogates(text: String): String {
        var out: StringBuilder? = null // allocated only when something has to change
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c.isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate()) {
                out?.append(c)?.append(text[i + 1])
                i += 2
                continue
            }
            if (c.isSurrogate()) {
                if (out == null) out = StringBuilder(text.length).append(text, 0, i)
                out.append('\uFFFD')
            } else {
                out?.append(c)
            }
            i++
        }
        return out?.toString() ?: text
    }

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
