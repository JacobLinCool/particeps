package cool.jacoblin.particeps.core.export

import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.zip.Deflater
import java.util.zip.Inflater
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Independently authenticated zlib frames in a PTCEXP02 export. */
internal object CompressedExportFrames {
    private const val FRAME_BYTES = 256 * 1024
    private const val MAXIMUM_COMPRESSED_BYTES = FRAME_BYTES + 1024
    private const val FRAME_HEADER_BYTES = 2 * Int.SIZE_BYTES
    private const val TAG_BYTES = 16
    private const val MAXIMUM_DOCUMENT_BYTES = 32L * 1024 * 1024 * 1024

    suspend fun <T> encrypt(
        output: OutputStream,
        key: SecretKey,
        nonce: ByteArray,
        context: ByteArray,
        writeDocument: suspend (OutputStream) -> T,
    ): T {
        val deflater = Deflater(Deflater.BEST_SPEED)
        return try {
            val frames = FrameOutput(output, FrameCipher(Cipher.ENCRYPT_MODE, key, nonce, context), deflater)
            val result = writeDocument(frames)
            frames.finish()
            result
        } finally {
            deflater.end()
        }
    }

    fun decrypt(
        input: InputStream,
        output: OutputStream,
        key: SecretKey,
        nonce: ByteArray,
        context: ByteArray,
    ) {
        val frameCipher = FrameCipher(Cipher.DECRYPT_MODE, key, nonce, context)
        val header = ByteBuffer.allocate(FRAME_HEADER_BYTES)
        val encrypted = ByteArray(MAXIMUM_COMPRESSED_BYTES + TAG_BYTES)
        val compressed = ByteArray(MAXIMUM_COMPRESSED_BYTES)
        val plaintext = ByteArray(FRAME_BYTES + 1)
        val inflater = Inflater()
        try {
            var documentBytes = 0L
            while (true) {
                input.readExact(header.array(), FRAME_HEADER_BYTES)
                val plaintextBytes = header.getInt(0)
                val compressedBytes = header.getInt(Int.SIZE_BYTES)
                val terminal = plaintextBytes == 0 && compressedBytes == 0
                require(terminal || (plaintextBytes in 1..FRAME_BYTES &&
                    compressedBytes in 1..MAXIMUM_COMPRESSED_BYTES)
                ) { "Invalid export frame lengths" }
                documentBytes += plaintextBytes
                require(documentBytes <= MAXIMUM_DOCUMENT_BYTES) { "Export document is too large" }
                val ciphertextBytes = compressedBytes + TAG_BYTES
                input.readExact(encrypted, ciphertextBytes)
                val decoded = frameCipher.next(header.array())
                    .doFinal(encrypted, 0, ciphertextBytes, compressed, 0)
                require(decoded == compressedBytes) { "Invalid compressed export size" }
                if (terminal) {
                    require(documentBytes > 0) { "Empty export document" }
                    require(input.read() == -1) { "Trailing bytes after final export frame" }
                    return
                }

                inflater.reset()
                inflater.setInput(compressed, 0, compressedBytes)
                var inflated = 0
                while (!inflater.finished() && inflated <= plaintextBytes) {
                    val written = inflater.inflate(plaintext, inflated, plaintextBytes + 1 - inflated)
                    if (written == 0) break
                    inflated += written
                }
                require(inflater.finished() && inflater.remaining == 0 && inflated == plaintextBytes) {
                    "Invalid compressed export frame"
                }
                output.write(plaintext, 0, inflated)
            }
        } finally {
            inflater.end()
        }
    }

    private class FrameOutput(
        private val destination: OutputStream,
        private val frameCipher: FrameCipher,
        private val deflater: Deflater,
    ) : OutputStream() {
        private val plaintext = ByteArray(FRAME_BYTES)
        private val compressed = ByteArray(MAXIMUM_COMPRESSED_BYTES)
        private val encrypted = ByteArray(MAXIMUM_COMPRESSED_BYTES + TAG_BYTES)
        private val header = ByteBuffer.allocate(FRAME_HEADER_BYTES)
        private var used = 0
        private var documentBytes = 0L

        override fun write(value: Int) {
            plaintext[used++] = value.toByte()
            if (used == FRAME_BYTES) writeFrame()
        }

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            require(offset >= 0 && length >= 0 && offset <= bytes.size - length)
            var copied = 0
            while (copied < length) {
                val count = minOf(FRAME_BYTES - used, length - copied)
                bytes.copyInto(plaintext, used, offset + copied, offset + copied + count)
                used += count
                copied += count
                if (used == FRAME_BYTES) writeFrame()
            }
        }

        /** Flushing the writer must preserve the current compression block. */
        override fun flush() = destination.flush()

        fun finish() {
            if (used > 0) writeFrame()
            check(documentBytes > 0) { "Empty export document" }
            seal(0, 0)
            destination.flush()
        }

        private fun writeFrame() {
            documentBytes += used
            check(documentBytes <= MAXIMUM_DOCUMENT_BYTES) { "Export document is too large" }
            deflater.reset()
            deflater.setInput(plaintext, 0, used)
            deflater.finish()
            var compressedBytes = 0
            while (!deflater.finished()) {
                val written = deflater.deflate(compressed, compressedBytes, compressed.size - compressedBytes)
                check(written > 0 || deflater.finished()) { "Compressed export frame is too large" }
                compressedBytes += written
            }
            seal(used, compressedBytes)
            used = 0
        }

        private fun seal(plaintextBytes: Int, compressedBytes: Int) {
            header.putInt(0, plaintextBytes)
            header.putInt(Int.SIZE_BYTES, compressedBytes)
            val ciphertextBytes = frameCipher.next(header.array()).doFinal(
                compressed, 0, compressedBytes, encrypted, 0,
            )
            destination.write(header.array())
            destination.write(encrypted, 0, ciphertextBytes)
        }
    }

    private class FrameCipher(
        private val mode: Int,
        private val key: SecretKey,
        private val nonce: ByteArray,
        context: ByteArray,
    ) {
        private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        private val aad = ByteBuffer.allocate(context.size + Long.SIZE_BYTES + FRAME_HEADER_BYTES).put(context)
        private val sequenceOffset = context.size
        private var sequence = 0L

        fun next(header: ByteArray): Cipher {
            val frameNonce = nonce.copyOf()
            val suffix = ByteBuffer.wrap(frameNonce)
            val nonceOffset = nonce.size - Long.SIZE_BYTES
            suffix.putLong(nonceOffset, suffix.getLong(nonceOffset) xor sequence)
            aad.putLong(sequenceOffset, sequence++)
            header.copyInto(aad.array(), sequenceOffset + Long.SIZE_BYTES)
            cipher.init(mode, key, GCMParameterSpec(TAG_BYTES * Byte.SIZE_BITS, frameNonce))
            cipher.updateAAD(aad.array())
            return cipher
        }
    }

    private fun InputStream.readExact(target: ByteArray, count: Int) {
        require(readNBytes(target, 0, count) == count) { "Truncated export frame" }
    }
}
