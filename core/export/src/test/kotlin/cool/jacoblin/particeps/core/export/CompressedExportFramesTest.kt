package cool.jacoblin.particeps.core.export

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.zip.DeflaterOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CompressedExportFramesTest {
    @Test
    fun streamsWholeFramesAndACompressedTail() = runBlocking {
        val plaintext = Random(27).nextBytes(FRAME_BYTES) + ByteArray(FRAME_BYTES + 123) { 42 }
        val encoded = encrypt(plaintext)
        val frames = frameOffsets(encoded)
        assertEquals(listOf(FRAME_BYTES, FRAME_BYTES, 123, 0), frames.map { ByteBuffer.wrap(encoded).getInt(it) })
        assertArrayEquals(plaintext, decrypt(encoded))
    }

    @Test
    fun rejectsMissingAppendedReorderedAndChangedFrames() = runBlocking {
        val encoded = encrypt(ByteArray(FRAME_BYTES + 73) { 42 })
        val (_, second, terminal) = frameOffsets(encoded)
        val damaged = listOf(
            encoded.copyOf(terminal),
            encoded.copyOf(encoded.size - 1),
            encoded + byteArrayOf(42),
            encoded.copyOfRange(second, terminal) + encoded.copyOfRange(0, second) +
                encoded.copyOfRange(terminal, encoded.size),
            encoded.copyOf().also { it[second + HEADER_BYTES] = (it[second + HEADER_BYTES] + 1).toByte() },
            encoded.copyOf().also { it[second + 3] = (it[second + 3] + 1).toByte() },
            encoded.copyOf().also { ByteBuffer.wrap(it).putInt(Int.SIZE_BYTES, FRAME_BYTES + 1025) },
        )
        damaged.forEach { assertThrows(Exception::class.java) { decrypt(it) } }
    }

    @Test
    fun rejectsInvalidZlibEvenWhenFrameTagIsValid() {
        val plaintext = ByteArray(1024) { 42 }
        val compressed = ByteArrayOutputStream().also { destination ->
            DeflaterOutputStream(destination).use { it.write(plaintext) }
        }.toByteArray()
        val damaged = listOf(
            firstFrame(plaintext.size - 1, compressed),
            firstFrame(plaintext.size + 1, compressed),
            firstFrame(plaintext.size, compressed.copyOf(compressed.size - 1)),
            firstFrame(plaintext.size, compressed + byteArrayOf(42)),
            firstFrame(plaintext.size, compressed + compressed),
        )
        damaged.forEach { frame ->
            val destination = ByteArrayOutputStream()
            assertThrows(IllegalArgumentException::class.java) {
                CompressedExportFrames.decrypt(frame.inputStream(), destination, key, nonce, context)
            }
            assertEquals(0, destination.size())
        }
    }

    private suspend fun encrypt(plaintext: ByteArray): ByteArray {
        val output = ByteArrayOutputStream()
        CompressedExportFrames.encrypt(output, key, nonce, context) { frames ->
            frames.write(plaintext[0].toInt())
            frames.write(plaintext, 1, 6)
            frames.flush()
            frames.write(plaintext, 7, plaintext.size - 7)
        }
        return output.toByteArray()
    }

    private fun decrypt(encoded: ByteArray): ByteArray = ByteArrayOutputStream().also { output ->
        CompressedExportFrames.decrypt(encoded.inputStream(), output, key, nonce, context)
    }.toByteArray()

    private fun frameOffsets(encoded: ByteArray): List<Int> = buildList {
        val frame = ByteBuffer.wrap(encoded)
        var offset = 0
        while (offset < encoded.size) {
            add(offset)
            offset += HEADER_BYTES + frame.getInt(offset + Int.SIZE_BYTES) + TAG_BYTES
        }
        assertEquals(encoded.size, offset)
    }

    private fun firstFrame(declaredBytes: Int, compressed: ByteArray): ByteArray {
        val header = ByteBuffer.allocate(HEADER_BYTES).putInt(declaredBytes).putInt(compressed.size).array()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BYTES * 8, nonce))
        cipher.updateAAD(context + ByteArray(Long.SIZE_BYTES) + header)
        return header + cipher.doFinal(compressed)
    }

    private companion object {
        const val FRAME_BYTES = 256 * 1024
        const val HEADER_BYTES = 8
        const val TAG_BYTES = 16
        val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        val nonce = ByteArray(12) { (it + 32).toByte() }
        val context = "PTCEXP02authenticated test context".toByteArray(Charsets.UTF_8)
    }
}
