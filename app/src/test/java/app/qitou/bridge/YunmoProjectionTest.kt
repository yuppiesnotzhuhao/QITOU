package app.qitou.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class YunmoProjectionTest {
    @Test
    fun yunmoSelectionUsesTcpTransport() {
        val selection = InstrumentSelection.fromStorage("yunmo_tcp")
        assertEquals(InstrumentSelection.YUNMO_TCP, selection)
        assertEquals(
            InstrumentTransport.YUNMO_TCP,
            InstrumentProjectionProfiles.forSelection(selection).transport,
        )
        assertEquals(
            "Yunmo 协议投屏",
            selection.label,
        )
        val profile = InstrumentProjectionProfiles.forSelection(selection)
        assertTrue(profile.yunmoJpeg)
        assertTrue(profile.yunmoMapNav)
    }

    @Test
    fun jpegStillWritesRealFrameIdAndMediaType() {
        val jpeg = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0x01, 0xff.toByte(), 0xd9.toByte())
        val frame = YunmoProtocol.encodeJpegEx(jpeg, frameId = 7)

        assertEquals(YunmoProtocol.MEDIA_TYPE_JPEG.toByte(), frame[15])
        assertEquals(7, le32(frame, 16))
        assertEquals(jpeg.size, le32(frame, 8))
        assertTrue(frame.copyOfRange(40, 40 + jpeg.size).contentEquals(jpeg))
    }

    @Test
    fun dimQueryAndModeFramesMatchTheOemShape() {
        val dim = YunmoProtocol.dimQueryFrame()
        assertEquals(0xfe.toByte(), dim[0])
        assertEquals(0xb0.toByte(), dim[4])
        assertEquals(3, dim[6].toInt())
        assertEquals(0xb8.toByte(), dim[dim.lastIndex])

        val start = YunmoProtocol.startMirrorFrames()
        assertEquals(2, start.size)
        assertEquals(0xb0.toByte(), start[0][4])
        assertEquals(0xa0.toByte(), start[1][4])
        assertEquals(7, start[0][8].toInt())
        assertEquals(7, start[1][8].toInt())

        val stop = YunmoProtocol.stopFrames()
        assertEquals(2, stop.size)
        assertEquals(2, stop[0][8].toInt())
        assertEquals(5, stop[1][8].toInt())
    }

    @Test
    fun h264FrameLeavesMetadataZeroAndPadsToBlocks() {
        val accessUnit = byteArrayOf(0, 0, 0, 1, 0x65, 0x12, 0x34)
        val frame = YunmoProtocol.encodeH264Ex(accessUnit, 1024, 464, frameId = 9)

        assertEquals(0xfe.toByte(), frame[0])
        assertEquals(YunmoProtocol.CMD_H264_EX.toByte(), frame[4])
        assertEquals(YunmoProtocol.MEDIA_TYPE_LEGACY.toByte(), frame[15])
        assertEquals(accessUnit.size, le32(frame, 8))
        for (index in 16 until 25) assertEquals(0, frame[index].toInt())
        assertEquals((frame.size - 40) % 32, 0)
        assertTrue(frame.copyOfRange(40, 40 + accessUnit.size).contentEquals(accessUnit))
    }

    @Test
    fun reportedCanvasIsUsedAsIs() {
        val report = YunmoProtocol.parseOkDimension(
            byteArrayOf(0, 0, 0, 0, 0x04, 0x00, 0x01, 0xd0.toByte()),
        )!!
        assertEquals(1024, report.reportedWidth)
        assertEquals(464, report.reportedHeight)
        assertEquals(1024 to 464, YunmoProtocol.encodeCanvas(report, 800, 480))
    }

    @Test
    fun displayAckParsesFrameId() {
        assertEquals(
            9,
            YunmoProtocol.parseAck(byteArrayOf(0, 9, 0, 0, 0)),
        )
    }

    private fun le32(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xff) or
            ((data[offset + 1].toInt() and 0xff) shl 8) or
            ((data[offset + 2].toInt() and 0xff) shl 16) or
            ((data[offset + 3].toInt() and 0xff) shl 24)
}
