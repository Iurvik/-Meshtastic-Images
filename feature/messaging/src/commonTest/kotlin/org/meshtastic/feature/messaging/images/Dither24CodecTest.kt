package org.meshtastic.feature.messaging.images

import org.meshtastic.core.repository.images.Dither24Codec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class Dither24CodecTest {
    @Test
    fun validatesCompleteRasterTransferInAnyPacketOrder() {
        val packets = (0 until 5).map { rasterPacket(index = it, quality = 32) }.reversed()

        val transfer = Dither24Codec.validateCompleteTransfer(packets)

        assertEquals(Dither24Codec.Mode.RASTER, transfer.mode)
        assertEquals(5, transfer.packetCount)
        assertEquals(160, transfer.width)
        assertEquals(120, transfer.height)
        assertEquals((0 until 5).toList(), transfer.packetHeaders.map { it.index })
    }

    @Test
    fun matchesJavaScriptHalfUpRasterDimensionRounding() {
        val transfer = Dither24Codec.validateCompleteTransfer(
            (0 until 5).map { rasterPacket(index = it, quality = 6) },
        )

        assertEquals(56, transfer.width)
        assertEquals(44, transfer.height)
    }

    @Test
    fun validatesCompletePortraitRasterTransfer() {
        val transfer = Dither24Codec.validateCompleteTransfer(
            (0 until 5).map { rasterPacket(index = it, portrait = true, quality = 0) },
        )

        assertEquals(24, transfer.width)
        assertEquals(32, transfer.height)
    }

    @Test
    fun validatesCompleteVectorTransferAndDimensions() {
        val transfer = Dither24Codec.validateCompleteTransfer(
            (0 until 5).map { vectorPacket(index = it, gridIndex = 3, cellIndex = 1) },
        )

        assertEquals(Dither24Codec.Mode.VECTOR, transfer.mode)
        assertEquals(128, transfer.width)
        assertEquals(96, transfer.height)
        assertEquals(8, transfer.cellSize)
    }

    @Test
    fun validatesPortraitVectorDimensions() {
        val transfer = Dither24Codec.validateCompleteTransfer(
            (0 until 5).map { vectorPacket(index = it, portrait = true, gridIndex = 3, cellIndex = 2) },
        )

        assertEquals(96, transfer.width)
        assertEquals(128, transfer.height)
        assertEquals(16, transfer.cellSize)
    }

    @Test
    fun rejectsInconsistentRepeatedVectorToneValues() {
        assertFailsWith<IllegalArgumentException> {
            Dither24Codec.validateCompleteTransfer(
                (0 until 5).map { index ->
                    vectorPacket(
                        index = index,
                        toneValues = if (index == 4) byteArrayOf(40.toByte(), 90.toByte(), 151.toByte(), 220.toByte())
                        else byteArrayOf(40.toByte(), 90.toByte(), 150.toByte(), 220.toByte()),
                    )
                },
            )
        }
    }

    @Test
    fun rejectsIncompleteTransfer() {
        assertFailsWith<IllegalArgumentException> {
            Dither24Codec.validateCompleteTransfer(
                (0 until 4).map { rasterPacket(index = it) },
            )
        }
    }

    @Test
    fun rejectsDuplicatePacketIndex() {
        assertFailsWith<IllegalArgumentException> {
            Dither24Codec.validateCompleteTransfer(
                listOf(
                    rasterPacket(index = 0),
                    rasterPacket(index = 0),
                    rasterPacket(index = 2),
                    rasterPacket(index = 3),
                    rasterPacket(index = 4),
                ),
            )
        }
    }

    @Test
    fun rejectsInconsistentModeOrientationAndParameter() {
        assertFailsWith<IllegalArgumentException> {
            Dither24Codec.validateCompleteTransfer(
                (0 until 5).map { rasterPacket(index = it) }.toMutableList().also {
                    it[4] = rasterPacket(index = 4, portrait = true)
                },
            )
        }
        assertFailsWith<IllegalArgumentException> {
            Dither24Codec.validateCompleteTransfer(
                (0 until 5).map { rasterPacket(index = it) }.toMutableList().also {
                    it[4] = rasterPacket(index = 4, quality = 1)
                },
            )
        }
        assertFailsWith<IllegalArgumentException> {
            Dither24Codec.validateCompleteTransfer(
                (0 until 5).map { rasterPacket(index = it) }.toMutableList().also {
                    it[4] = vectorPacket(index = 4)
                },
            )
        }
    }

    @Test
    fun rejectsReservedModesExtraValuesAndInvalidParameters() {
        assertFailsWith<IllegalArgumentException> {
            Dither24Codec.decodePacket(byteArrayOf(0x40, 0x50, 0, 1))
        }
        assertFailsWith<IllegalArgumentException> {
            Dither24Codec.decodePacket(byteArrayOf(0x00, 0x51, 0, 1))
        }
        assertFailsWith<IllegalArgumentException> {
            Dither24Codec.decodePacket(byteArrayOf(0x00, 0x50, 33, 1))
        }
        // Grid 80 with 16-pixel cells is not a valid reference encoder combination.
        assertFailsWith<IllegalArgumentException> {
            Dither24Codec.decodePacket(
                byteArrayOf(0x20, 0x50, 6, 0, 0, 0, 0, 1),
            )
        }
    }

    @Test
    fun rejectsInvalidPacketCountIndexAndLength() {
        assertFailsWith<IllegalArgumentException> {
            Dither24Codec.decodePacket(byteArrayOf(0x00, 0x40, 0, 1))
        }
        assertFailsWith<IllegalArgumentException> {
            Dither24Codec.decodePacket(byteArrayOf(0x05, 0x50, 0, 1))
        }
        assertFailsWith<IllegalArgumentException> {
            Dither24Codec.decodePacket(byteArrayOf(0x20, 0x50, 12, 0, 0, 0, 0))
        }
    }

    private fun rasterPacket(
        index: Int,
        portrait: Boolean = false,
        quality: Int = 0,
    ): ByteArray = byteArrayOf(
        ((if (portrait) 0x10 else 0) or index).toByte(),
        0x50,
        quality.toByte(),
        0x55,
    )

    private fun vectorPacket(
        index: Int,
        portrait: Boolean = false,
        gridIndex: Int = 3,
        cellIndex: Int = 1,
        toneValues: ByteArray = byteArrayOf(40.toByte(), 90.toByte(), 150.toByte(), 220.toByte()),
    ): ByteArray = byteArrayOf(
        (0x20 or (if (portrait) 0x10 else 0) or index).toByte(),
        0x50,
        ((gridIndex shl 2) or cellIndex).toByte(),
        *toneValues,
        0x55,
    )
}
