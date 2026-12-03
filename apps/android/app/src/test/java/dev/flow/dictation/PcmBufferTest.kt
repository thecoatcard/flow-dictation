package dev.flow.dictation

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PcmBufferTest {
    @Test
    fun growsPastItsFirstSizeAndKeepsEveryByte() {
        val buffer = PcmBuffer()
        val chunk = ByteArray(3_200) { (it % 251).toByte() }
        repeat(500) { buffer.write(chunk, 0, chunk.size) } // 1.6 MB, past the first 1 MiB
        assertEquals(1_600_000, buffer.size)
        assertArrayEquals(chunk, buffer.slice(3_200 * 499, 3_200))
    }

    @Test
    fun resetStartsOver() {
        val buffer = PcmBuffer()
        buffer.write(ByteArray(10) { 1 }, 0, 10)
        buffer.reset()
        buffer.write(ByteArray(4) { 7 }, 0, 4)
        assertEquals(4, buffer.size)
        assertArrayEquals(byteArrayOf(7, 7, 7, 7), buffer.slice(0, 4))
    }

    /** The gateway closes a live session above 50 frames or 256 KiB per second. The backlog replay must stay under both. */
    @Test
    fun backlogReplayStaysUnderTheGatewayLimits() {
        val framesPerSecond = 1000.0 / FlowBubbleService.FLUSH_GAP_MS
        val bytesPerSecond = framesPerSecond * FlowBubbleService.FLUSH_FRAME_BYTES
        val live = 10 * 3_200 // the mic keeps streaming at the same time
        assertTrue(framesPerSecond + 10 < 50)
        assertTrue(bytesPerSecond + live < 256 * 1024)
        assertTrue(FlowBubbleService.FLUSH_FRAME_BYTES % 2 == 0) // 16-bit PCM needs an even byte count
    }
}
