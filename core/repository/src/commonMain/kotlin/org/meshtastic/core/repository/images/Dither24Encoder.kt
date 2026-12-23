package org.meshtastic.core.repository.images

/**
 * Dither24 packet encoder ported from the reference dither24.html arithmetic coder.
 *
 * This layer encodes already-prepared quantized planes and vector contours. Image analysis,
 * palette selection and contour extraction remain upstream responsibilities.
 */
object Dither24Encoder {
    data class Contour(val layer: Int, val points: List<Dither24Decoder.Point>)

    /**
     * Encodes a raster image into P packets. Every block row must be assigned exactly once.
     * Packet row assignments may differ from the reference optimizer; the wire format does not.
     */
    fun encodeRaster(
        image: Dither24Decoder.RasterImage,
        packetCount: Int,
        rowsByPacket: List<List<Int>>,
        portrait: Boolean = image.height > image.width,
    ): List<ByteArray> {
        require(packetCount in Dither24Codec.MIN_PACKET_COUNT..Dither24Codec.MAX_PACKET_COUNT)
        require(rowsByPacket.size == packetCount)
        require(image.width > 0 && image.height > 0)
        require(image.width % 4 == 0 && image.height % 4 == 0)
        require(image.blockWidth == image.width / 4 && image.blockHeight == image.height / 4)
        require(image.luminance.size == image.width * image.height)
        require(image.chromaBlue.size == image.blockWidth * image.blockHeight)
        require(image.chromaRed.size == image.blockWidth * image.blockHeight)
        require(image.luminance.all { it in 0..15 })
        require(image.chromaBlue.all { it in 0..14 } && image.chromaRed.all { it in 0..14 })
        val longSide = maxOf(image.width, image.height)
        require(longSide in 32..160 && (longSide - 32) % 4 == 0)
        val quality = (longSide - 32) / 4
        val shortSide = 4 * kotlin.math.floor(longSide * 0.75 / 4.0 + 0.5).toInt()
        require(minOf(image.width, image.height) == shortSide)
        require((image.height > image.width) == portrait || image.width == image.height)
        validateRowAssignments(rowsByPacket, image.blockHeight)

        return rowsByPacket.mapIndexed { index, rows ->
            val encoder = ArithmeticEncoder()
            val lumaModels = newFourModels()
            val blueModels = newFourModels()
            val redModels = newFourModels()
            encoder.bits(rows.size, 6)
            rows.forEach { encoder.bits(it, 6) }
            for (row in rows) {
                encodePlane(
                    encoder,
                    image.luminance.copyOfRange(row * 4 * image.width, (row + 1) * 4 * image.width),
                    image.width, 4, 16, lumaModels,
                )
                encodePlane(
                    encoder,
                    image.chromaBlue.copyOfRange(row * image.blockWidth, (row + 1) * image.blockWidth),
                    image.blockWidth, 1, 15, blueModels,
                )
                encodePlane(
                    encoder,
                    image.chromaRed.copyOfRange(row * image.blockWidth, (row + 1) * image.blockWidth),
                    image.blockWidth, 1, 15, redModels,
                )
            }
            makePacket(mode = 0, portrait = portrait, index = index, packetCount = packetCount,
                parameter = quality, payload = encoder.finish())
        }
    }

    /**
     * Encodes a prepared raster using the reference encoder's adaptive row-cost assignment.
     * Rows are distributed across packets and refined against actual arithmetic-coded sizes.
     */
    fun encodeRasterOptimized(
        image: Dither24Decoder.RasterImage,
        packetCount: Int,
        portrait: Boolean = image.height > image.width,
    ): List<ByteArray> {
        require(packetCount in Dither24Codec.MIN_PACKET_COUNT..Dither24Codec.MAX_PACKET_COUNT)
        val assignments = assignRasterRows(image, packetCount)
        return encodeRaster(image, packetCount, assignments, portrait)
    }

    private fun assignRasterRows(
        image: Dither24Decoder.RasterImage,
        packetCount: Int,
    ): List<List<Int>> {
        val costs = rasterRowCosts(image)
        val loads = DoubleArray(packetCount)
        val owned = Array(packetCount) { HashSet<Int>() }
        val packets = Array(packetCount) { ArrayList<Int>() }
        costs.indices.sortedByDescending { costs[it] }.forEach { row ->
            val order = (0 until packetCount).sortedBy { loads[it] }
            val minimum = loads[order.first()]
            val tolerance = minimum * 0.25 + 8.0
            val selected = order.firstOrNull { packet ->
                loads[packet] <= minimum + tolerance &&
                    row - 1 !in owned[packet] && row + 1 !in owned[packet]
            } ?: order.first()
            packets[selected] += row
            owned[selected] += row
            loads[selected] += costs[row] + 1.0
        }

        val result = packets.map { it.sorted().toMutableList() }.toMutableList()
        val lengths = result.map { rasterPayload(image, it).size }.toMutableList()
        for (iteration in 0 until 40) {
            val heaviest = lengths.indices.maxBy { lengths[it] }
            val lightest = lengths.indices.minBy { lengths[it] }
            if (lengths[heaviest] <= Dither24Codec.MAX_PACKET_SIZE - Dither24Codec.HEADER_SIZE ||
                heaviest == lightest
            ) break
            var best: Triple<List<Int>, List<Int>, Pair<Int, Int>>? = null
            for (row in result[heaviest]) {
                if (row - 1 in result[lightest] || row + 1 in result[lightest]) continue
                val from = result[heaviest].filter { it != row }
                val to = (result[lightest] + row).sorted()
                val fromLength = rasterPayload(image, from).size
                val toLength = rasterPayload(image, to).size
                val maximum = maxOf(fromLength, toLength)
                if (maximum < lengths[heaviest] &&
                    (best == null || maximum < maxOf(best.third.first, best.third.second))
                ) {
                    best = Triple(from, to, fromLength to toLength)
                }
            }
            val move = best ?: break
            result[heaviest] = move.first.toMutableList()
            result[lightest] = move.second.toMutableList()
            lengths[heaviest] = move.third.first
            lengths[lightest] = move.third.second
        }
        require(lengths.all { it <= Dither24Codec.MAX_PACKET_SIZE - Dither24Codec.HEADER_SIZE }) {
            "Raster rows cannot fit within the Dither24 packet budget"
        }
        return result
    }

    private fun rasterRowCosts(image: Dither24Decoder.RasterImage): DoubleArray {
        val encoder = ArithmeticEncoder()
        val lumaModels = newFourModels()
        val blueModels = newFourModels()
        val redModels = newFourModels()
        val costs = DoubleArray(image.blockHeight)
        var previousLength = 0
        for (row in 0 until image.blockHeight) {
            encodeRasterRow(image, row, encoder, lumaModels, blueModels, redModels)
            val length = encoder.estimatedLength
            costs[row] = (length - previousLength).toDouble() + 0.5
            previousLength = length
        }
        return costs
    }

    private fun rasterPayload(image: Dither24Decoder.RasterImage, rows: List<Int>): ByteArray {
        val encoder = ArithmeticEncoder()
        val lumaModels = newFourModels()
        val blueModels = newFourModels()
        val redModels = newFourModels()
        encoder.bits(rows.size, 6)
        rows.forEach { encoder.bits(it, 6) }
        rows.forEach { row ->
            encodeRasterRow(image, row, encoder, lumaModels, blueModels, redModels)
        }
        return encoder.finish()
    }

    private fun encodeRasterRow(
        image: Dither24Decoder.RasterImage,
        row: Int,
        encoder: ArithmeticEncoder,
        lumaModels: Array<IntArray>,
        blueModels: Array<IntArray>,
        redModels: Array<IntArray>,
    ) {
        encodePlane(
            encoder,
            image.luminance.copyOfRange(row * 4 * image.width, (row + 1) * 4 * image.width),
            image.width, 4, 16, lumaModels,
        )
        encodePlane(
            encoder,
            image.chromaBlue.copyOfRange(row * image.blockWidth, (row + 1) * image.blockWidth),
            image.blockWidth, 1, 15, blueModels,
        )
        encodePlane(
            encoder,
            image.chromaRed.copyOfRange(row * image.blockWidth, (row + 1) * image.blockWidth),
            image.blockWidth, 1, 15, redModels,
        )
    }

    /**
     * Encodes vector contours and chroma rows. Each contour and each chroma row must be
     * assigned to exactly one packet. Four shared tone values precede each entropy stream.
     */
    fun encodeVector(
        image: Dither24Decoder.VectorImage,
        packetCount: Int,
        contoursByPacket: List<List<Contour>>,
        rowsByPacket: List<List<Int>>,
        portrait: Boolean = image.gridHeight > image.gridWidth,
    ): List<ByteArray> {
        require(packetCount in Dither24Codec.MIN_PACKET_COUNT..Dither24Codec.MAX_PACKET_COUNT)
        require(contoursByPacket.size == packetCount && rowsByPacket.size == packetCount)
        require(image.gridWidth > 0 && image.gridHeight > 0)
        require(image.toneValues.size == 4 && image.toneValues.all { it in 0..255 })
        val grid = maxOf(image.gridWidth, image.gridHeight)
        val gridIndex = intArrayOf(64, 80, 96, 128, 160, 192).indexOf(grid)
        require(gridIndex >= 0)
        require(minOf(image.gridWidth, image.gridHeight) == grid * 3 / 4)
        require((image.gridHeight > image.gridWidth) == portrait || image.gridWidth == image.gridHeight)
        val cellIndex = intArrayOf(4, 8, 16).indexOf(image.cellSize)
        require(cellIndex >= 0 && image.gridWidth % image.cellSize == 0 &&
            image.gridHeight % image.cellSize == 0)
        val blockWidth = image.gridWidth / image.cellSize
        val blockHeight = image.gridHeight / image.cellSize
        require(image.chromaBlue.size == blockWidth * blockHeight)
        require(image.chromaRed.size == blockWidth * blockHeight)
        require(image.chromaBlue.all { it in 0..14 } && image.chromaRed.all { it in 0..14 })
        validateRowAssignments(rowsByPacket, blockHeight)
        require(contoursByPacket.all { it.size <= 64 }) {
            "A Dither24 packet cannot contain more than 64 contours"
        }
        val allContours = contoursByPacket.flatten()
        require(allContours.size <= 16 * 64)
        allContours.forEach { contour ->
            require(contour.layer in 0..2)
            require(contour.points.size in 3..90)
            require(contour.points.all {
                it.x in 0 until image.gridWidth && it.y in 0 until image.gridHeight
            })
        }

        val parameter = (gridIndex shl 2) or cellIndex
        return (0 until packetCount).map { packetIndex ->
            val encoder = ArithmeticEncoder()
            val contourCountModel = newModel()
            val pointCountModel = newModel()
            val deltaXModel = newModel()
            val deltaYModel = newModel()
            val blueModels = newFourModels()
            val redModels = newFourModels()
            val contours = contoursByPacket[packetIndex]
            encodeUnsigned(encoder, contourCountModel, contours.size)
            val xBits = bitsFor(image.gridWidth)
            val yBits = bitsFor(image.gridHeight)
            for (contour in contours) {
                encoder.bits(contour.layer, 2)
                encodeUnsigned(encoder, pointCountModel, contour.points.size - 3)
                val first = contour.points.first()
                encoder.bits(first.x, xBits)
                encoder.bits(first.y, yBits)
                for (pointIndex in 1 until contour.points.size) {
                    val previous = contour.points[pointIndex - 1]
                    encodeUnsigned(encoder, deltaXModel, zigZag(contour.points[pointIndex].x - previous.x))
                    encodeUnsigned(encoder, deltaYModel, zigZag(contour.points[pointIndex].y - previous.y))
                }
            }
            val rows = rowsByPacket[packetIndex]
            encoder.bits(rows.size, 6)
            rows.forEach { encoder.bits(it, 6) }
            for (row in rows) {
                encodePlane(encoder,
                    image.chromaBlue.copyOfRange(row * blockWidth, (row + 1) * blockWidth),
                    blockWidth, 1, 15, blueModels)
                encodePlane(encoder,
                    image.chromaRed.copyOfRange(row * blockWidth, (row + 1) * blockWidth),
                    blockWidth, 1, 15, redModels)
            }
            val entropy = encoder.finish()
            val payload = ByteArray(4 + entropy.size)
            image.toneValues.forEachIndexed { i, tone -> payload[i] = tone.toByte() }
            entropy.copyInto(payload, 4)
            makePacket(mode = 1, portrait = portrait, index = packetIndex,
                packetCount = packetCount, parameter = parameter, payload = payload)
        }
    }

    private fun validateRowAssignments(assignments: List<List<Int>>, rowCount: Int) {
        val seen = BooleanArray(rowCount)
        assignments.forEach { rows ->
            require(rows.size <= rowCount)
            require(rows.size <= 63)
            require(rows.all { it in 0 until rowCount })
            require(rows.toSet().size == rows.size)
            rows.forEach { row ->
                require(!seen[row]) { "A Dither24 row is assigned to multiple packets" }
                seen[row] = true
            }
        }
        require(seen.all { it }) { "Every Dither24 row must be assigned to a packet" }
    }

    private fun makePacket(
        mode: Int,
        portrait: Boolean,
        index: Int,
        packetCount: Int,
        parameter: Int,
        payload: ByteArray,
    ): ByteArray {
        val packet = ByteArray(Dither24Codec.HEADER_SIZE + payload.size)
        packet[0] = ((mode shl 5) or (if (portrait) 0x10 else 0) or index).toByte()
        packet[1] = (packetCount shl 4).toByte()
        packet[2] = parameter.toByte()
        payload.copyInto(packet, Dither24Codec.HEADER_SIZE)
        require(packet.size <= Dither24Codec.MAX_PACKET_SIZE) {
            "Encoded Dither24 packet exceeds 192 bytes"
        }
        return packet
    }

    private fun bitsFor(value: Int): Int =
        kotlin.math.ceil(kotlin.math.ln(value + 1.0) / kotlin.math.ln(2.0)).toInt()

    private fun zigZag(value: Int): Int = if (value >= 0) value * 2 else -value * 2 - 1

    private fun newModel() = IntArray(32) { 1024 }
    private fun newFourModels() = Array(4) { newModel() }

    private fun encodeUnsigned(encoder: ArithmeticEncoder, model: IntArray, value: Int) {
        require(value >= 0)
        val number = value + 1
        val prefixBits = 31 - number.countLeadingZeroBits()
        require(prefixBits <= 15) { "Dither24 unsigned value exceeds codec limit" }
        repeat(prefixBits) { encoder.bit(model, it, 1) }
        if (prefixBits < 15) encoder.bit(model, prefixBits, 0)
        for (bitIndex in prefixBits - 1 downTo 0) {
            val bit = (number ushr bitIndex) and 1
            if (bitIndex == prefixBits - 1) encoder.bit(model, 16 + prefixBits, bit)
            else encoder.raw(bit)
        }
    }

    private fun encodePlane(
        encoder: ArithmeticEncoder,
        values: IntArray,
        width: Int,
        height: Int,
        modulus: Int,
        models: Array<IntArray>,
    ) {
        require(values.size == width * height)
        val half = (modulus + 1) / 2
        for (y in 0 until height) {
            for (x in 0 until width) {
                val index = y * width + x
                val a = if (x > 0) values[index - 1] else if (y > 0) values[index - width] else 0
                val b = if (y > 0) values[index - width] else a
                val c = if (x > 0 && y > 0) values[index - width - 1] else b
                val prediction = medianEdge(a, b, c)
                val residual = ((values[index] - prediction) % modulus + modulus) % modulus
                val signed = if (residual >= half) residual - modulus else residual
                val context = context(a, b, c, modulus)
                encodeUnsigned(encoder, models[context], zigZag(signed))
            }
        }
    }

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

    private fun medianEdge(a: Int, b: Int, c: Int): Int = when {
        c >= maxOf(a, b) -> minOf(a, b)
        c <= minOf(a, b) -> maxOf(a, b)
        else -> a + b - c
    }

    /** 32-bit range coder matching the JavaScript AE implementation byte-for-byte. */
    private class ArithmeticEncoder {
        private var low = 0uL
        private var range = 0xFFFF_FFFFu
        private var cache = 0
        private var cacheSize = 1
        private val output = ArrayList<Int>()
        val estimatedLength: Int get() = output.size + cacheSize

        private fun shiftLow() {
            if (low < 0xFF00_0000uL || low >= 0x1_0000_0000uL) {
                val carry = if (low >= 0x1_0000_0000uL) 1 else 0
                var value = cache
                do {
                    output += (value + carry) and 0xFF
                    value = 0xFF
                    cacheSize--
                } while (cacheSize != 0)
                cache = ((low shr 24) and 0xFFuL).toInt()
            }
            cacheSize++
            low = (low and 0x00FF_FFFFuL) shl 8
        }

        private fun normalize() {
            while (range < 0x0100_0000u) {
                range = range shl 8
                shiftLow()
            }
        }

        fun bit(model: IntArray, index: Int, bit: Int) {
            val probability = model[index].toUInt()
            val bound = (range shr 11) * probability
            if (bit == 0) {
                range = bound
                model[index] += (2048 - model[index]) shr 5
            } else {
                low += bound.toULong()
                range -= bound
                model[index] -= model[index] shr 5
            }
            normalize()
        }

        fun raw(bit: Int) {
            val bound = (range shr 11) * 1024u
            if (bit == 0) range = bound
            else {
                low += bound.toULong()
                range -= bound
            }
            normalize()
        }

        fun bits(value: Int, count: Int) {
            require(count in 0..16 && value >= 0 && (count == 16 || value < (1 shl count)))
            for (index in count - 1 downTo 0) raw((value ushr index) and 1)
        }

        fun finish(): ByteArray {
            for (shift in 32 downTo 8 step 8) {
                val unit = 1uL shl shift
                val rounded = ((low + unit - 1uL) / unit) * unit
                if (rounded < low + range.toULong()) {
                    low = rounded
                    break
                }
            }
            repeat(5) { shiftLow() }
            val result = output.drop(1).toMutableList()
            while (result.isNotEmpty() && result.last() == 0) result.removeAt(result.lastIndex)
            return ByteArray(result.size) { result[it].toByte() }
        }
    }
}
