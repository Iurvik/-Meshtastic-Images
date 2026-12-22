package org.meshtastic.core.repository.images

/**
 * Pure Kotlin Dither24 payload decoder. Packet framing is validated before any entropy
 * decoding; all decoded dimensions and collection counts are bounded by the wire profile.
 */
object Dither24Decoder {
    data class Contour(val toneLayer: Int, val points: List<Point>)
    data class Point(val x: Int, val y: Int)

    sealed interface DecodedImage {
        val width: Int
        val height: Int

        data class Raster(
            override val width: Int,
            override val height: Int,
            val luma: IntArray,
            val cb: IntArray,
            val cr: IntArray,
            val missingRows: Int,
        ) : DecodedImage

        data class Vector(
            override val width: Int,
            override val height: Int,
            val cellSize: Int,
            val tones: List<Int>,
            val contours: List<Contour>,
            val cb: IntArray,
            val cr: IntArray,
            val missingChromaRows: Int,
        ) : DecodedImage
    }

    private const val MAX_CONTOURS_PER_PACKET = 256
    private const val MAX_POINTS_PER_PACKET = 4096
    private const val MAX_POINTS_PER_CONTOUR = 90

    fun decode(packets: List<ByteArray>): DecodedImage {
        val transfer = Dither24Codec.validateCompleteTransfer(packets)
        val byIndex = arrayOfNulls<ByteArray>(transfer.packetCount)
        packets.forEach { packet ->
            val index = Dither24Codec.decodePacket(packet).index
            byIndex[index] = packet
        }
        val ordered = byIndex.map { requireNotNull(it) { "Missing Dither24 packet" } }
        return when (transfer.mode) {
            Dither24Codec.Mode.RASTER -> decodeRaster(ordered, transfer.width, transfer.height)
            Dither24Codec.Mode.VECTOR -> decodeVector(
                ordered,
                transfer.width,
                transfer.height,
                requireNotNull(transfer.cellSize),
                requireNotNull(transfer.toneValues),
            )
        }
    }

    private fun decodeRaster(packets: List<ByteArray>, width: Int, height: Int): DecodedImage.Raster {
        val blockWidth = width / 4
        val blockHeight = height / 4
        val luma = IntArray(width * height)
        val cb = IntArray(blockWidth * blockHeight) { 7 }
        val cr = IntArray(blockWidth * blockHeight) { 7 }
        val seenRows = BooleanArray(blockHeight)

        packets.forEach { packet ->
            val decoder = ArithmeticDecoder(packet, Dither24Codec.HEADER_SIZE)
            val lumaModels = models4()
            val cbModels = models4()
            val crModels = models4()
            val rowCount = decoder.readBits(6)
            require(rowCount <= blockHeight) { "Invalid Dither24 raster row count" }
            val rows = IntArray(rowCount) { decoder.readBits(6) }
            require(rows.distinct().size == rows.size) { "Duplicate Dither24 raster row" }
            rows.forEach { row ->
                require(row in 0 until blockHeight) { "Dither24 raster row is out of bounds" }
                require(!seenRows[row]) { "Dither24 raster row occurs in multiple packets" }
                val decodedLuma = decodePlane(decoder, width, 4, 16, lumaModels)
                decodedLuma.copyInto(luma, row * 4 * width)
                decodePlane(decoder, blockWidth, 1, 15, cbModels).copyInto(cb, row * blockWidth)
                decodePlane(decoder, blockWidth, 1, 15, crModels).copyInto(cr, row * blockWidth)
                seenRows[row] = true
            }
        }

        require(seenRows.all { it }) { "Dither24 raster transfer is missing encoded rows" }
        return DecodedImage.Raster(width, height, luma, cb, cr, 0)
    }

    private fun decodeVector(
        packets: List<ByteArray>,
        width: Int,
        height: Int,
        cellSize: Int,
        tones: List<Int>,
    ): DecodedImage.Vector {
        val gridWidth = width
        val gridHeight = height
        val blockWidth = gridWidth / cellSize
        val blockHeight = gridHeight / cellSize
        val cb = IntArray(blockWidth * blockHeight) { 7 }
        val cr = IntArray(blockWidth * blockHeight) { 7 }
        val seenRows = BooleanArray(blockHeight)
        val contours = ArrayList<Contour>()

        packets.forEach { packet ->
            val decoder = ArithmeticDecoder(packet, Dither24Codec.HEADER_SIZE + 4)
            val contourCount = decoder.readUnsigned(models())
            require(contourCount <= MAX_CONTOURS_PER_PACKET) { "Too many Dither24 contours in packet" }
            val countBefore = contours.size
            var packetPointCount = 0
            val xBits = ceilLog2(gridWidth + 1)
            val yBits = ceilLog2(gridHeight + 1)

            repeat(contourCount) {
                val layer = decoder.readBits(2)
                require(layer in 0..2) { "Invalid Dither24 contour tone layer" }
                val pointCount = decoder.readUnsigned(models()) + 3
                require(pointCount in 3..MAX_POINTS_PER_CONTOUR) { "Invalid Dither24 contour point count" }
                packetPointCount += pointCount
                require(packetPointCount <= MAX_POINTS_PER_PACKET) { "Too many Dither24 contour points in packet" }

                val points = ArrayList<Point>(pointCount)
                var x = decoder.readBits(xBits)
                var y = decoder.readBits(yBits)
                require(x in 0 until gridWidth && y in 0 until gridHeight) {
                    "Dither24 contour start point is out of bounds"
                }
                points += Point(x, y)
                repeat(pointCount - 1) {
                    x += unZigZag(decoder.readUnsigned(models()))
                    y += unZigZag(decoder.readUnsigned(models()))
                    require(x in 0 until gridWidth && y in 0 until gridHeight) {
                        "Dither24 contour point is out of bounds"
                    }
                    points += Point(x, y)
                }
                contours += Contour(layer, points)
            }
            require(contours.size - countBefore == contourCount) { "Invalid Dither24 contour payload" }

            val rowCount = decoder.readBits(6)
            require(rowCount <= blockHeight) { "Invalid Dither24 vector row count" }
            val rows = IntArray(rowCount) { decoder.readBits(6) }
            require(rows.distinct().size == rows.size) { "Duplicate Dither24 vector row" }
            val cbModels = models4()
            val crModels = models4()
            rows.forEach { row ->
                require(row in 0 until blockHeight) { "Dither24 vector row is out of bounds" }
                require(!seenRows[row]) { "Dither24 vector row occurs in multiple packets" }
                decodePlane(decoder, blockWidth, 1, 15, cbModels).copyInto(cb, row * blockWidth)
                decodePlane(decoder, blockWidth, 1, 15, crModels).copyInto(cr, row * blockWidth)
                seenRows[row] = true
            }
        }

        require(seenRows.all { it }) { "Dither24 vector transfer is missing chroma rows" }
        return DecodedImage.Vector(width, height, cellSize, tones, contours, cb, cr, 0)
    }

    private fun decodePlane(
        decoder: ArithmeticDecoder,
        width: Int,
        height: Int,
        modulus: Int,
        contexts: Array<IntArray>,
    ): IntArray {
        val values = IntArray(width * height)
        val half = modulus / 2
        for (y in 0 until height) {
            for (x in 0 until width) {
                val i = y * width + x
                val a = if (x > 0) values[i - 1] else if (y > 0) values[i - width] else 0
                val b = if (y > 0) values[i - width] else a
                val c = if (x > 0 && y > 0) values[i - width - 1] else b
                val prediction = medianPredictor(a, b, c)
                val context = contextOf(a, b, c, modulus)
                val residual = unZigZag(decoder.readUnsigned(contexts[context]))
                values[i] = ((prediction + residual) % modulus + modulus) % modulus
                // Keep this local explicit check: it also protects later color conversion.
                require(values[i] in 0 until modulus)
                if (half < 0) error("Unreachable")
            }
        }
        return values
    }

    private fun medianPredictor(a: Int, b: Int, c: Int): Int =
        if (c >= maxOf(a, b)) minOf(a, b)
        else if (c <= minOf(a, b)) maxOf(a, b)
        else a + b - c

    private fun contextOf(a: Int, b: Int, c: Int, modulus: Int): Int {
        if (modulus == 15) return 0
        val texture = kotlin.math.abs(a - c) + kotlin.math.abs(b - c)
        val k = modulus / 16
        return when {
            texture == 0 -> 0
            texture <= 2 * k -> 1
            texture <= 5 * k -> 2
            else -> 3
        }
    }

    private fun unZigZag(value: Int): Int =
        if ((value and 1) != 0) -((value + 1) / 2) else value / 2

    private fun ceilLog2(value: Int): Int {
        require(value > 1)
        return 32 - Integer.numberOfLeadingZeros(value - 1)
    }

    private fun models(): IntArray = IntArray(32) { 1024 }
    private fun models4(): Array<IntArray> = Array(4) { models() }

    /** JavaScript-compatible unsigned 32-bit arithmetic coder decoder. */
    private class ArithmeticDecoder(packet: ByteArray, offset: Int) {
        private val bytes = packet.copyOfRange(offset, packet.size)
        private var position = 0
        private var range = 0xFFFF_FFFFL
        private var code = 0L

        init {
            repeat(4) { code = ((code shl 8) or nextByte().toLong()) and MASK }
        }

        private fun nextByte(): Int = if (position < bytes.size) bytes[position++].toInt() and 0xFF else 0

        private fun normalize() {
            while (range < TOP) {
                range = (range shl 8) and MASK
                code = ((code shl 8) or nextByte().toLong()) and MASK
            }
        }

        fun readBit(model: IntArray, index: Int): Int {
            val probability = model[index]
            val bound = (range ushr 11) * probability
            val bit = if (code < bound) {
                range = bound
                model[index] = probability + ((2048 - probability) ushr 5)
                0
            } else {
                code -= bound
                range -= bound
                model[index] = probability - (probability ushr 5)
                1
            }
            normalize()
            return bit
        }

        private fun readRawBit(): Int {
            val bound = (range ushr 11) * 1024
            val bit = if (code < bound) {
                range = bound
                0
            } else {
                code -= bound
                range -= bound
                1
            }
            normalize()
            return bit
        }

        fun readBits(count: Int): Int {
            require(count in 0..16) { "Invalid Dither24 raw bit count" }
            var value = 0
            repeat(count) { value = (value shl 1) or readRawBit() }
            return value
        }

        fun readUnsigned(model: IntArray): Int {
            var prefix = 0
            while (prefix < 15 && readBit(model, prefix) != 0) prefix++
            var value = 1
            for (bit in prefix - 1 downTo 0) {
                val next = if (bit == prefix - 1) readBit(model, 16 + prefix) else readRawBit()
                value = (value shl 1) or next
            }
            return value - 1
        }

        private companion object {
            const val MASK = 0xFFFF_FFFFL
            const val TOP = 0x0100_0000L
        }
    }
}
