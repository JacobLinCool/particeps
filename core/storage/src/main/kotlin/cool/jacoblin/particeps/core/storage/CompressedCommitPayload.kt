package cool.jacoblin.particeps.core.storage

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.util.zip.Deflater
import java.util.zip.Inflater

/** A bounded commit JSON document, compressed before encryption. */
internal object CompressedCommitPayload {
    const val MAXIMUM_JSON_BYTES = 32 * 1024 * 1024
    // zlib's deflate bound for 32 MiB at the default strategy is below 16 KiB of overhead.
    const val MAXIMUM_PAYLOAD_BYTES = MAXIMUM_JSON_BYTES + 64 * 1024

    fun encode(json: ByteArray): ByteArray {
        require(json.size in 2..MAXIMUM_JSON_BYTES) { "Engine commit exceeds the frame contract" }
        val compressed = ByteArrayOutputStream()
        DataOutputStream(compressed).writeInt(json.size)
        val deflater = Deflater(Deflater.BEST_SPEED)
        try {
            deflater.setInput(json)
            deflater.finish()
            val buffer = ByteArray(minOf(json.size + 64, 8 * 1024))
            while (!deflater.finished()) {
                val count = deflater.deflate(buffer)
                check(count > 0) { "Commit compressor made no progress" }
                compressed.write(buffer, 0, count)
            }
        } finally {
            deflater.end()
        }
        return compressed.toByteArray().also {
            check(it.size <= MAXIMUM_PAYLOAD_BYTES) { "Compressed commit exceeds the frame contract" }
        }
    }

    fun decode(payload: ByteArray): ByteArray {
        require(payload.size in Int.SIZE_BYTES + 1..MAXIMUM_PAYLOAD_BYTES) { "Invalid compressed commit size" }
        val jsonSize = ByteBuffer.wrap(payload).int
        require(jsonSize in 2..MAXIMUM_JSON_BYTES) { "Invalid uncompressed commit size" }
        val json = ByteArray(jsonSize)
        val inflater = Inflater()
        try {
            inflater.setInput(payload, Int.SIZE_BYTES, payload.size - Int.SIZE_BYTES)
            var offset = 0
            while (offset < json.size && !inflater.finished()) {
                val count = inflater.inflate(json, offset, json.size - offset)
                require(count > 0 || inflater.finished()) { "Compressed commit is incomplete" }
                offset += count
            }
            // Allow the inflater to consume the zlib trailer when the output exactly fills the buffer.
            val surplus = if (inflater.finished()) 0 else inflater.inflate(ByteArray(1))
            require(offset == jsonSize && surplus == 0 && inflater.finished() && inflater.remaining == 0) {
                "Compressed commit length does not match its frame"
            }
            return json
        } finally {
            inflater.end()
        }
    }
}
