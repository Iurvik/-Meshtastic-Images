package org.meshtastic.core.repository.images

/**
 * Strict parser for the Dither24 packet envelope defined by the reference dither24.html.
 *
 * This validates packet framing and transfer-wide metadata only. Entropy decoding and
 * reconstruction are deliberately separate; callers must not treat packet bodies as pixels.
 */
object Dither24Codec {
    const val HEADER_SIZE = 3
    const val MAX_PACKET_SIZE = 192
    const val MIN_PACKET_COUNT = 5
    const val MAX_PACKET_COUNT = 12

    private const val MODE_RASTER = 0
    private const val MODE_VECTOR = 1
    private const val MAX_RASTER_QUALITY = 32

    private val grids = intArrayOf(64, 80, 96, 128, 160, 192)
    private val cells = intArrayOf(4, 8, 16)

    enum class Mode { RASTER, VECTOR }

    data class PacketHeader(
        val mode: Mode,
        val portrait: Boolean,
        val index: Int,
        val packetCount: Int,
        val extra: Int,
        val parameter: Int,
        val width: Int,
        val height: Int,
        val cellSize: Int?,
        val toneValues: List<Int>?,
    )

    /**
     * Transfer metadata common to every packet. [packetHeaders] are returned in index order.
     */
    data class Transfer(
        val mode: Mode,
        val portrait: Boolean,
        val packetCount: Int,
        val parameter: Int,
        val width: Int,
        val height: Int,
        val cellSize: Int?,
        val toneValues: List<Int>?,
        val packetHeaders: List<PacketHeader>,
    )

    fun decodePacket(packet: ByteArray): PacketHeader {
        require(packet.size in (HEADER_SIZE + 1)..MAX_PACKET_SIZE) {
            "Dither24 packet size must be between 4 and 192 bytes"
        }

        val first = packet[0].toInt() and 0xFF
        val second = packet[1].toInt() and 0xFF
        val modeValue = first ushr 5
        val portrait = ((first ushr 4) and 1) != 0
        val index = first and 0x0F
        val packetCount = second ushr 4
        val extra = second and 0x0F
        val parameter = packet[2].toInt() and 0xFF

        require(packetCount in MIN_PACKET_COUNT..MAX_PACKET_COUNT) {
            "Unsupported Dither24 packet count"
        }
        require(index < packetCount) { "Dither24 packet index is outside packet count" }
        require(extra == 0) { "Unsupported Dither24 extra header value" }

        return when (modeValue) {
            MODE_RASTER -> {
                require(parameter in 0..MAX_RASTER_QUALITY) {
                    "Invalid Dither24 raster quality index"
                }
                val longSide = 32 + 4 * parameter
                // JavaScript Math.round() rounds positive half-values upward; keep wire dimensions identical.
                val shortSide = 4 * kotlin.math.floor(longSide * 0.75 / 4.0 + 0.5).toInt()
                require(packet.size > HEADER_SIZE) { "Raster packet has no encoded body" }
                PacketHeader(
                    mode = Mode.RASTER,
                    portrait = portrait,
                    index = index,
                    packetCount = packetCount,
                    extra = extra,
                    parameter = parameter,
                    width = if (portrait) shortSide else longSide,
                    height = if (portrait) longSide else shortSide,
                    cellSize = null,
                    toneValues = null,
                )
            }
            MODE_VECTOR -> {
                require(packet.size >= HEADER_SIZE + 4 + 1) {
                    "Vector packet must contain four tone values and an encoded body"
                }
                val gridIndex = parameter ushr 2
                val cellIndex = parameter and 0x03
                require(gridIndex in grids.indices && cellIndex in cells.indices) {
                    "Invalid Dither24 vector grid or cell index"
                }
                val grid = grids[gridIndex]
                val cell = cells[cellIndex]
                val shortSide = grid * 3 / 4
                require(grid % cell == 0 && shortSide % cell == 0) {
                    "Vector cell size must divide both image dimensions"
                }
                PacketHeader(
                    mode = Mode.VECTOR,
                    portrait = portrait,
                    index = index,
                    packetCount = packetCount,
                    extra = extra,
                    parameter = parameter,
                    width = if (portrait) grid * 3 / 4 else grid,
                    height = if (portrait) grid else grid * 3 / 4,
                    cellSize = cell,
                    toneValues = packet.copyOfRange(HEADER_SIZE, HEADER_SIZE + 4)
                        .map { it.toInt() and 0xFF },
                )
            }
            else -> throw IllegalArgumentException("Unsupported Dither24 mode")
        }
    }

    /**
     * Validates a complete set of codec packets, regardless of input order.
     *
     * Every index must occur exactly once and all transfer-wide header fields must agree.
     */
    fun validateCompleteTransfer(packets: List<ByteArray>): Transfer {
        require(packets.isNotEmpty()) { "Dither24 transfer has no packets" }
        val parsed = packets.map(::decodePacket)
        val first = parsed.first()
        require(parsed.size == first.packetCount) {
            "Dither24 transfer is incomplete"
        }

        val ordered = arrayOfNulls<PacketHeader>(first.packetCount)
        parsed.forEach { header ->
            require(
                header.mode == first.mode &&
                    header.portrait == first.portrait &&
                    header.packetCount == first.packetCount &&
                    header.extra == first.extra &&
                    header.parameter == first.parameter &&
                    header.width == first.width &&
                    header.height == first.height &&
                    header.cellSize == first.cellSize &&
                    header.toneValues == first.toneValues,
            ) {
                "Inconsistent Dither24 packet metadata"
            }
            require(ordered[header.index] == null) {
                "Duplicate Dither24 packet index"
            }
            ordered[header.index] = header
        }

        val headers = ordered.mapIndexed { index, header ->
            requireNotNull(header) { "Missing Dither24 packet index $index" }
        }
        return Transfer(
            mode = first.mode,
            portrait = first.portrait,
            packetCount = first.packetCount,
            parameter = first.parameter,
            width = first.width,
            height = first.height,
            cellSize = first.cellSize,
            toneValues = first.toneValues,
            packetHeaders = headers,
        )
    }
}
