package cool.jacoblin.particeps.core.storage

import java.nio.ByteBuffer
import java.util.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CompressedCommitPayloadTest {
    @Test
    fun repetitiveAndIncompressibleBytesRoundTrip() {
        val repetitive = "{\"event_type\":\"GYROSCOPE_SAMPLE\"}".repeat(1_000).toByteArray()
        val compressed = CompressedCommitPayload.encode(repetitive)
        assertTrue(compressed.size * 4 < repetitive.size)
        assertArrayEquals(repetitive, CompressedCommitPayload.decode(compressed))

        val incompressible = ByteArray(128 * 1024).also(Random(12)::nextBytes)
        assertArrayEquals(incompressible, CompressedCommitPayload.decode(CompressedCommitPayload.encode(incompressible)))
    }

    @Test
    fun incorrectDecodedLengthsAndNonexactZlibStreamsAreRejected() {
        val source = "{\"event_type\":\"GYROSCOPE_SAMPLE\"}".toByteArray()
        val payload = CompressedCommitPayload.encode(source)
        val invalid = listOf(
            payload.copyOf().also { ByteBuffer.wrap(it).putInt(source.size + 1) },
            payload.copyOf().also { ByteBuffer.wrap(it).putInt(source.size - 1) },
            payload.copyOf().also { ByteBuffer.wrap(it).putInt(Int.MAX_VALUE) },
            payload.copyOf(payload.size - 1),
            payload + 0.toByte(),
        )
        invalid.forEach { input ->
            assertThrows(IllegalArgumentException::class.java) { CompressedCommitPayload.decode(input) }
        }
    }
}
