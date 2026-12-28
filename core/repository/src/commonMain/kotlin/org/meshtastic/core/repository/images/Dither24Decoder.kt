package org.meshtastic.core.repository.images

/**
 * Dither24 entropy decoder ported from the reference dither24.html implementation.
 *
 * Decoding is intentionally partial-transfer friendly: missing packet indexes and missing
 * chroma rows are reported instead of making the whole image unusable.
 */
object Dither24Decoder {
    private const val MAX_PACKET_CONTOURS = 64
    private const val MAX_CONTOUR_POINTS = 90
    private const val MAX_TOTAL_CONTOURS = 16 * MAX_PACKET_CONTOURS
    private const val NORMALIZATION_LIMIT = 0x0100_0000u

    private val grids = intArrayOf(64, 80, 96, 128, 160, 192)
    private val cells = intArrayOf(4, 8, 16)

    data class Point(val x: Int, val y: Int)

    data class RasterImage(
        val width: Int,
        val height: Int,
        val blockWidth: Int,
        val blockHeight: Int,
        val luminance: IntArray,
        val chromaBlue: IntArray,
        val chromaRed: IntArray,
        val missingRows: Int,
        val receivedRows: BooleanArray,
    )

    data class VectorImage(
        val gridWidth: Int,
        val gridHeight: Int,
        val cellSize: Int,
        val toneValues: IntArray,
        /** Three layers, each containing closed contours in grid coordinates. */
        val layers: List<List<List<Point>>>,
        val chromaBlue: IntArray,
        val chromaRed: IntArray,
        val missingRows: Int,
        val receivedRows: BooleanArray,
    )

    sealed interface DecodedImage {
        data class Raster(val image: RasterImage) : DecodedImage
        data class Vector(val image: VectorImage) : DecodedImage
    }

    /**
     * Decodes any non-empty subset of a Dither24 transfer.
     * All supplied packets must belong to one transfer and have unique packet indexes.
     */
    fun decode(packets: List<ByteArray>): DecodedImage {
        require(packets.isNotEmpty()) { "Dither24 transfer has no packets" }
        val header = Dither24Codec.decodePacket(packets.first())
        return when (header.mode) {
            Dither24Codec.Mode.RASTER -> DecodedImage.Raster(decodeRaster(packets))
            Dither24Codec.Mode.VECTOR -> DecodedImage.Vector(decodeVector(packets))
        }
    }

    fun decodeRaster(packets: List<ByteArray>): RasterImage {
        val transfer = validateSubset(packets, Dither24Codec.Mode.RASTER)
        val first = transfer.first().second
        val width = first.width
        val height = first.height
        val blockWidth = width / 4
        val blockHeight = height / 4
        val luminance = IntArray(width * height)
        val chromaBlue = IntArray(blockWidth * blockHeight) { 7 }
        val chromaRed = IntArray(blockWidth * blockHeight) { 7 }
        val receivedRows = BooleanArray(blockHeight)

        for ((packet, header) in transfer) {
            val decoder = ArithmeticDecoder(packet, Dither24Codec.HEADER_SIZE)
            val luminanceModels = newFourModels()
            val blueModels = newFourModels()
            val redModels = newFourModels()
            val rowCount = decoder.bits(6)
            require(rowCount <= blockHeight) { "Raster packet contains too many rows" }
            val rows = IntArray(rowCount) { decoder.bits(6) }
            require(rows.all { it in 0 until blockHeight }) { "Raster row index is outside image bounds" }
            require(rows.toSet().size == rows.size) { "Raster packet contains duplicate rows" }
            require(rows.none { receivedRows[it] }) {
                "Raster row is assigned to multiple packets"
            }

            for (row in rows) {
                val decodedLuminance = decodePlane(decoder, width, 4, 16, luminanceModels)
                decodedLuminance.copyInto(luminance, row * 4 * width)

                val decodedBlue = decodePlane(decoder, blockWidth, 1, 15, blueModels)
                decodedBlue.copyInto(chromaBlue, row * blockWidth)

                val decodedRed = decodePlane(decoder, blockWidth, 1, 15, redModels)
                decodedRed.copyInto(chromaRed, row * blockWidth)
                receivedRows[row] = true
            }
        }

        return RasterImage(
            width = width,
            height = height,
            blockWidth = blockWidth,
            blockHeight = blockHeight,
            luminance = luminance,
            chromaBlue = chromaBlue,
            chromaRed = chromaRed,
            missingRows = receivedRows.count { !it },
            receivedRows = receivedRows,
        )
    }

    fun decodeVector(packets: List<ByteArray>): VectorImage {
        val transfer = validateSubset(packets, Dither24Codec.Mode.VECTOR)
        val firstPacket = transfer.first().first
        val header = transfer.first().second
        val parameter = header.parameter
        val gridIndex = parameter ushr 2
        val cellIndex = parameter and 0x03
        require(gridIndex in grids.indices && cellIndex in cells.indices) {
            "Invalid Dither24 vector grid or cell index"
        }

        val grid = grids[gridIndex]
        val cell = cells[cellIndex]
        val gridWidth = header.width
        val gridHeight = header.height
        val blockWidth = gridWidth / cell
        val blockHeight = gridHeight / cell
        val toneValues = IntArray(4) { firstPacket[Dither24Codec.HEADER_SIZE + it].toInt() and 0xFF }
        val allContours = mutableListOf<Contour>()
        val chromaBlue = IntArray(blockWidth * blockHeight) { 7 }
        val chromaRed = IntArray(blockWidth * blockHeight) { 7 }
        val receivedRows = BooleanArray(blockHeight)

        for ((packet, _) in transfer) {
            val decoder = ArithmeticDecoder(packet, Dither24Codec.HEADER_SIZE + 4)
            val contourCountModel = newModel()
            val pointCountModel = newModel()
            val deltaXModel = newModel()
            val deltaYModel = newModel()
            val blueModels = newFourModels()
            val redModels = newFourModels()

            val contourCount = decoder.unsigned(contourCountModel)
            require(contourCount <= MAX_PACKET_CONTOURS) {
                "Vector packet contains too many contours"
            }
            require(allContours.size + contourCount <= MAX_TOTAL_CONTOURS) {
                "Vector transfer contains too many contours"
            }

            repeat(contourCount) {
                val layer = decoder.bits(2)
                require(layer in 0..2) { "Reserved vector contour layer" }
                val pointCount = decoder.unsigned(pointCountModel) + 3
                require(pointCount in 3..MAX_CONTOUR_POINTS) {
                    "Vector contour point count is outside supported bounds"
                }

                val points = ArrayList<Point>(pointCount)
                var x = decoder.bits(bitWidth(gridWidth))
                var y = decoder.bits(bitWidth(gridHeight))
                require(x in 0 until gridWidth && y in 0 until gridHeight) {
                    "Vector contour starts outside grid bounds"
                }
                points += Point(x, y)

                repeat(pointCount - 1) {
                    x += unZigZag(decoder.unsigned(deltaXModel))
                    y += unZigZag(decoder.unsigned(deltaYModel))
                    require(x in 0 until gridWidth && y in 0 until gridHeight) {
                        "Vector contour leaves grid bounds"
                    }
                    points += Point(x, y)
                }
                allContours += Contour(layer, points)
            }

            val rowCount = decoder.bits(6)
            require(rowCount <= blockHeight) { "Vector packet contains too many chroma rows" }
            val rows = IntArray(rowCount) { decoder.bits(6) }
            require(rows.all { it in 0 until blockHeight }) {
                "Vector chroma row index is outside image bounds"
            }
            require(rows.toSet().size == rows.size) {
                "Vector packet contains duplicate chroma rows"
            }
            require(rows.none { receivedRows[it] }) {
                "Vector chroma row is assigned to multiple packets"
            }

            for (row in rows) {
                decodePlane(decoder, blockWidth, 1, 15, blueModels)
                    .copyInto(chromaBlue, row * blockWidth)
                decodePlane(decoder, blockWidth, 1, 15, redModels)
                    .copyInto(chromaRed, row * blockWidth)
                receivedRows[row] = true
            }
        }

        val layers = List(3) { layer ->
            allContours.filter { it.layer == layer }.map { it.points }
        }
        return VectorImage(
            gridWidth = gridWidth,
            gridHeight = gridHeight,
            cellSize = cell,
            toneValues = toneValues,
            layers = dropOrphanContours(layers),
            chromaBlue = chromaBlue,
            chromaRed = chromaRed,
            missingRows = receivedRows.count { !it },
            receivedRows = receivedRows,
        )
    }

    private fun validateSubset(
        packets: List<ByteArray>,
        expectedMode: Dither24Codec.Mode,
    ): List<Pair<ByteArray, Dither24Codec.PacketHeader>> {
        require(packets.isNotEmpty()) { "Dither24 transfer has no packets" }
        val parsed = packets.map { it to Dither24Codec.decodePacket(it) }
        val first = parsed.first().second
        require(first.mode == expectedMode) { "Unexpected Dither24 mode" }
        require(parsed.size <= first.packetCount) { "Too many Dither24 packets" }

        val seen = BooleanArray(first.packetCount)
        for ((packet, header) in parsed) {
            require(header.mode == first.mode &&
                header.portrait == first.portrait &&
                header.packetCount == first.packetCount &&
                header.extra == first.extra &&
                header.parameter == first.parameter &&
                header.width == first.width &&
                header.height == first.height &&
                header.cellSize == first.cellSize &&
                header.toneValues == first.toneValues
            ) { "Inconsistent Dither24 packet metadata" }
            require(!seen[header.index]) { "Duplicate Dither24 packet index" }
            seen[header.index] = true
            if (expectedMode == Dither24Codec.Mode.VECTOR) {
                require(packet.size >= Dither24Codec.HEADER_SIZE + 5) {
                    "Vector packet has no encoded body"
                }
            }
        }
        return parsed.sortedBy { it.second.index }
    }

    private data class Contour(val layer: Int, val points: List<Point>)

    private fun dropOrphanContours(layers: List<List<List<Point>>>): List<List<List<Point>>> =
        layers.map { contours ->
            val outers = contours.filter { signedArea(it) > 0 }.map(::bounds)
            contours.filter { contour ->
                signedArea(contour) > 0 || outers.any { outer -> contains(bounds(contour), outer) }
            }
        }

    private data class Bounds(val minX: Int, val minY: Int, val maxX: Int, val maxY: Int)

    private fun bounds(points: List<Point>): Bounds {
        require(points.isNotEmpty()) { "Contour cannot be empty" }
        var minX = points.first().x
        var minY = points.first().y
        var maxX = minX
        var maxY = minY
        for (point in points.drop(1)) {
            minX = minOf(minX, point.x)
            minY = minOf(minY, point.y)
            maxX = maxOf(maxX, point.x)
            maxY = maxOf(maxY, point.y)
        }
        return Bounds(minX, minY, maxX, maxY)
    }

    private fun contains(inner: Bounds, outer: Bounds): Boolean =
        inner.minX >= outer.minX && inner.minY >= outer.minY &&
            inner.maxX <= outer.maxX && inner.maxY <= outer.maxY

    private fun signedArea(points: List<Point>): Long {
        var area = 0L
        for (index in points.indices) {
            val current = points[index]
            val next = points[(index + 1) % points.size]
            area += current.x.toLong() * next.y - next.x.toLong() * current.y
        }
        return area
    }

    private fun bitWidth(value: Int): Int = kotlin.math.ceil(kotlin.math.ln(value + 1.0) / kotlin.math.ln(2.0)).toInt()

    private fun unZigZag(value: Int): Int =
        if ((value and 1) != 0) -((value + 1) / 2) else value / 2

    private fun newModel(): IntArray = IntArray(32) { 1024 }
    private fun newFourModels(): Array<IntArray> = Array(4) { newModel() }

    private fun context(a: Int, b: Int, c: Int, modulus: Int): Int {
        if (modulus == 15) return 0
        val texture = kotlin.math.abs(a - c) + kotlin.math.abs(b - c)
        val threshold = modulus / 16
        return when {
            texture == 0 -> 0
            texture <= 2 * threshold -> 1
            texture <= 5 * threshold -> 2
            else -> 3
        }
    }

    private fun decodePlane(
        decoder: ArithmeticDecoder,
        width: Int,
        height: Int,
        modulus: Int,
        models: Array<IntArray>,
    ): IntArray {
        val result = IntArray(width * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val index = y * width + x
                val a = if (x > 0) result[index - 1] else if (y > 0) result[index - width] else 0
                val b = if (y > 0) result[index - width] else a
                val c = if (x > 0 && y > 0) result[index - width - 1] else b
                val prediction = medianEdge(a, b, c)
                val residual = unZigZag(decoder.unsigned(models[context(a, b, c, modulus)]))
                result[index] = ((prediction + residual) % modulus + modulus) % modulus
            }
        }
        return result
    }

    private fun medianEdge(a: Int, b: Int, c: Int): Int = when {
        c >= maxOf(a, b) -> minOf(a, b)
        c <= minOf(a, b) -> maxOf(a, b)
        else -> a + b - c
    }

    private class ArithmeticDecoder(private val bytes: ByteArray, offset: Int) {
        private var position = offset
        private var range = 0xFFFF_FFFFu
        private var code = 0u

        init {
            repeat(4) {
                code = (code shl 8) or nextByte().toUInt()
            }
        }

        private fun nextByte(): Int =
            if (position < bytes.size) bytes[position++].toInt() and 0xFF else 0

        private fun normalize() {
            while (range < NORMALIZATION_LIMIT) {
                range = range shl 8
                code = (code shl 8) or nextByte().toUInt()
            }
        }

        private fun bit(model: IntArray, index: Int): Int {
            val probability = model[index].toUInt()
            val bound = (range shr 11) * probability
            val result = if (code < bound) {
                range = bound
                model[index] = model[index] + ((2048 - model[index]) shr 5)
                0
            } else {
                code -= bound
                range -= bound
                model[index] = model[index] - (model[index] shr 5)
                1
            }
            normalize()
            return result
        }

        private fun raw(): Int {
            val bound = (range shr 11) * 1024u
            val result = if (code < bound) {
                range = bound
                0
            } else {
                code -= bound
                range -= bound
                1
            }
            normalize()
            return result
        }

        fun bits(count: Int): Int {
            require(count in 0..16) { "Unsupported raw bit count" }
            var value = 0
            repeat(count) { value = (value shl 1) or raw() }
            return value
        }

        fun unsigned(model: IntArray): Int {
            var prefix = 0
            while (prefix < 15 && bit(model, prefix) != 0) prefix++
            var value = 1
            for (index in prefix - 1 downTo 0) {
                val next = if (index == prefix - 1) bit(model, 16 + prefix) else raw()
                value = (value shl 1) or next
            }
            return value - 1
        }
    }
}
