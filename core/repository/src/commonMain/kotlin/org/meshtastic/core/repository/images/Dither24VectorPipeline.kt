package org.meshtastic.core.repository.images

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Automatic photo-to-vector preparation and Dither24 packetization.
 *
 * This is a platform-independent port of the reference prepVec/vectorEncode path.
 * The working image is cropped to 4:3, reduced to a grayscale relief, split into
 * four Otsu-derived tones, traced into closed contours and colored per tone cell.
 */
object Dither24VectorPipeline {
    data class Result(
        val packets: List<ByteArray>,
        val image: Dither24Decoder.VectorImage,
        val workingWidth: Int,
        val workingHeight: Int,
        val contourCount: Int,
        val includedContours: Int,
        val cellSize: Int,
        val portrait: Boolean,
    )

    private data class PixelData(
        val width: Int,
        val height: Int,
        val red: FloatArray,
        val green: FloatArray,
        val blue: FloatArray,
        val luminance: FloatArray,
    )

    private data class Item(
        val layer: Int,
        val points: List<Dither24Decoder.Point>,
        val signedArea: Double,
        val importance: Double,
    )

    fun encode(
        rgba: ByteArray,
        sourceWidth: Int,
        sourceHeight: Int,
        packetCount: Int,
        portrait: Boolean = sourceHeight > sourceWidth,
        workingLongSide: Int = 192,
        gridLongSide: Int = 128,
        thresholdShift: Int = -10,
        contourTolerance: Double = 1.0,
    ): Result {
        require(sourceWidth > 0 && sourceHeight > 0)
        require(rgba.size == sourceWidth * sourceHeight * 4)
        require(packetCount in Dither24Codec.MIN_PACKET_COUNT..Dither24Codec.MAX_PACKET_COUNT)
        require(workingLongSide in setOf(96, 128, 160, 192, 256, 320, 384))
        require(gridLongSide in intArrayOf(64, 80, 96, 128, 160, 192))
        require(contourTolerance.isFinite() && contourTolerance in 0.5..3.0)
        require(thresholdShift in -50..30)

        val workingShortSide = workingLongSide * 3 / 4
        val workingWidth = if (portrait) workingShortSide else workingLongSide
        val workingHeight = if (portrait) workingLongSide else workingShortSide
        val gridWidth = if (portrait) gridLongSide * 3 / 4 else gridLongSide
        val gridHeight = if (portrait) gridLongSide else gridLongSide * 3 / 4
        val pixels = preparePixels(rgba, sourceWidth, sourceHeight, workingWidth, workingHeight)
        val radius = (12.0 * workingLongSide / 256.0).roundToInt()
        val blurred = boxBlur(pixels.luminance, workingWidth, workingHeight, radius)
        val enhanced = FloatArray(pixels.luminance.size) { i ->
            (pixels.luminance[i] + 1.5f * (pixels.luminance[i] - blurred[i])).coerceIn(0f, 255f)
        }

        val middle = otsu(enhanced)
        val lowerValues = enhanced.filter { it < middle }.toFloatArray()
        val upperValues = enhanced.filter { it >= middle }.toFloatArray()
        val thresholds = intArrayOf(
            (otsu(lowerValues) + thresholdShift).coerceIn(2, 253),
            (middle + thresholdShift).coerceIn(2, 253),
            (otsu(upperValues) + thresholdShift).coerceIn(2, 253),
        ).sorted().distinct()
        val actualThresholds = if (thresholds.size == 3) thresholds else {
            // Flat or near-flat images can collapse Otsu thresholds. Spread them deterministically.
            val center = thresholds.firstOrNull() ?: middle
            listOf((center - 24).coerceIn(2, 253), center.coerceIn(2, 253),
                (center + 24).coerceIn(2, 253)).distinct().let { values ->
                if (values.size == 3) values else listOf(64, 128, 192)
            }
        }
        val edges = listOf(0) + actualThresholds + 256
        val fills = IntArray(4) { band ->
            var sum = 0.0
            var count = 0
            for (value in enhanced) {
                if (value >= edges[band] && value < edges[band + 1]) {
                    sum += value
                    count++
                }
            }
            (if (count > 0) sum / count else (edges[band] + edges[band + 1]) / 2.0)
                .roundToInt().coerceIn(0, 255)
        }

        val scale = gridWidth.toDouble() / workingWidth
        val allItems = ArrayList<Item>()
        actualThresholds.forEachIndexed { layer, threshold ->
            val binary = ByteArray(enhanced.size) { if (enhanced[it] < threshold) 1 else 0 }
            trace(binary, workingWidth, workingHeight).forEach { raw ->
                val simplified = shrinkLoop(
                    simplifyClosed(raw, contourTolerance).map { point ->
                        Dither24Decoder.Point(
                            (point.x * scale).roundToInt().coerceIn(0, gridWidth - 1),
                            (point.y * scale).roundToInt().coerceIn(0, gridHeight - 1),
                        )
                    }.distinctConsecutive(),
                    contourTolerance,
                )
                if (simplified.size >= 3 && polygonArea(simplified) >= 3.0 * contourTolerance * contourTolerance) {
                    val area = signedArea(simplified)
                    val perimeter = perimeter(simplified)
                    allItems += Item(layer, simplified, area, abs(area) + 2.0 * perimeter)
                }
            }
        }
        allItems.sortByDescending { it.importance }

        val gridIndex = intArrayOf(64, 80, 96, 128, 160, 192).indexOf(gridLongSide)
        require(gridIndex >= 0)
        val cells = intArrayOf(4, 8, 16).filter { gridWidth % it == 0 && gridHeight % it == 0 }
        var best: Result? = null
        for (cell in cells) {
            val maxContours = min(allItems.size, packetCount * 64)
            var included = maxContours
            while (included >= 0) {
                val selected = selectWithoutOrphanHoles(allItems.take(included))
                val image = buildVectorImage(
                    selected, fills, enhanced, actualThresholds, pixels,
                    workingWidth, workingHeight, gridWidth, gridHeight, cell,
                )
                val packetSet = try {
                    packetize(image, selected, packetCount, portrait)
                } catch (_: IllegalArgumentException) {
                    null
                }
                if (packetSet != null && packetSet.all { it.size <= Dither24Codec.MAX_PACKET_SIZE }) {
                    val result = Result(packetSet, image, workingWidth, workingHeight,
                        allItems.size, selected.size, cell, portrait)
                    if (best == null || result.includedContours > best.includedContours ||
                        (result.includedContours == best.includedContours && result.cellSize < best.cellSize)
                    ) best = result
                    break
                }
                if (included == 0) break
                included = max(0, included - max(1, included / 20))
            }
            if (best != null && best.includedContours == allItems.size) break
        }
        return best ?: throw IllegalArgumentException("Vector image cannot fit the requested Dither24 packet budget")
    }

    private fun packetize(
        image: Dither24Decoder.VectorImage,
        selected: List<Item>,
        packetCount: Int,
        portrait: Boolean,
    ): List<ByteArray> {
        val contourBuckets = Array(packetCount) { mutableListOf<Dither24Encoder.Contour>() }
        val contourLoads = DoubleArray(packetCount)
        selected.forEach { item ->
            val target = contourLoads.indices.minBy { contourLoads[it] }
            contourBuckets[target] += Dither24Encoder.Contour(item.layer, item.points)
            contourLoads[target] += item.points.size * 1.3 + 6.0
        }

        val rowCount = image.gridHeight / image.cellSize
        val rowLoads = DoubleArray(packetCount)
        val rowBuckets = Array(packetCount) { mutableListOf<Int>() }
        val blockWidth = image.gridWidth / image.cellSize
        val rowCosts = DoubleArray(rowCount) { row ->
            var cost = 1.0
            for (x in 0 until blockWidth) {
                val index = row * blockWidth + x
                cost += if (x == 0) 2.0 else
                    1.0 + abs(image.chromaBlue[index] - image.chromaBlue[index - 1]) * 0.15 +
                    abs(image.chromaRed[index] - image.chromaRed[index - 1]) * 0.15
            }
            cost
        }
        rowCosts.indices.sortedByDescending { rowCosts[it] }.forEach { row ->
            val candidates = rowLoads.indices.sortedBy { rowLoads[it] }
            val target = candidates.firstOrNull { packet ->
                row - 1 !in rowBuckets[packet] && row + 1 !in rowBuckets[packet]
            } ?: candidates.first()
            rowBuckets[target] += row
            rowLoads[target] += rowCosts[row] + contourLoads[target] * 0.015
        }

        fun encode(): List<ByteArray> = Dither24Encoder.encodeVector(
            image, packetCount, contourBuckets.map { it.toList() },
            rowBuckets.map { it.sorted() }, portrait,
        )
        var packets = encode()
        repeat(64) {
            val lengths = packets.map { it.size }
            val heavy = lengths.indices.maxBy { lengths[it] }
            val light = lengths.indices.minBy { lengths[it] }
            if (lengths[heavy] <= Dither24Codec.MAX_PACKET_SIZE || heavy == light) return packets
            var bestMove: (() -> Unit)? = null
            var bestPackets: List<ByteArray>? = null
            var bestMaximum = lengths[heavy]
            for (index in contourBuckets[heavy].indices) {
                val item = contourBuckets[heavy].removeAt(index)
                contourBuckets[light].add(item)
                val candidate = encode()
                val maximum = candidate.maxOf { it.size }
                contourBuckets[light].removeAt(contourBuckets[light].lastIndex)
                contourBuckets[heavy].add(index, item)
                if (maximum < bestMaximum) {
                    bestMaximum = maximum
                    bestMove = {
                        contourBuckets[heavy].removeAt(index)
                        contourBuckets[light].add(item)
                    }
                    bestPackets = candidate
                }
            }
            for (index in rowBuckets[heavy].indices) {
                val row = rowBuckets[heavy].removeAt(index)
                if (row - 1 in rowBuckets[light] || row + 1 in rowBuckets[light]) {
                    rowBuckets[heavy].add(index, row)
                    continue
                }
                rowBuckets[light].add(row)
                val candidate = encode()
                val maximum = candidate.maxOf { it.size }
                rowBuckets[light].remove(row)
                rowBuckets[heavy].add(index, row)
                if (maximum < bestMaximum) {
                    bestMaximum = maximum
                    bestMove = {
                        rowBuckets[heavy].removeAt(index)
                        rowBuckets[light].add(row)
                        rowBuckets[light].sort()
                    }
                    bestPackets = candidate
                }
            }
            if (bestMove == null) return packets
            bestMove.invoke()
            packets = bestPackets ?: encode()
        }
        return packets
    }

    private fun buildVectorImage(
        selected: List<Item>,
        fills: IntArray,
        enhanced: FloatArray,
        thresholds: List<Int>,
        pixels: PixelData,
        workingWidth: Int,
        workingHeight: Int,
        gridWidth: Int,
        gridHeight: Int,
        cellSize: Int,
    ): Dither24Decoder.VectorImage {
        val layers = List(3) { layer ->
            selected.filter { it.layer == layer }.map { it.points }
        }
        val blockWidth = gridWidth / cellSize
        val blockHeight = gridHeight / cellSize
        val chromaBlue = IntArray(blockWidth * blockHeight) { 7 }
        val chromaRed = IntArray(blockWidth * blockHeight) { 7 }
        val bandEdges = listOf(0) + thresholds + 256
        for (by in 0 until blockHeight) for (bx in 0 until blockWidth) {
            val left = bx * cellSize * workingWidth / gridWidth
            val right = ((bx + 1) * cellSize * workingWidth / gridWidth).coerceAtMost(workingWidth)
            val top = by * cellSize * workingHeight / gridHeight
            val bottom = ((by + 1) * cellSize * workingHeight / gridHeight).coerceAtMost(workingHeight)
            val counts = IntArray(4)
            val blueSums = DoubleArray(4)
            val redSums = DoubleArray(4)
            for (y in top until bottom) for (x in left until right) {
                val pixel = y * workingWidth + x
                val band = bandIndex(enhanced[pixel], bandEdges)
                counts[band]++
                val luma = pixels.luminance[pixel].toDouble()
                blueSums[band] += (pixels.blue[pixel] - luma) * 0.564
                redSums[band] += (pixels.red[pixel] - luma) * 0.713
            }
            var dominant = 0
            for (band in 1..3) if (counts[band] > counts[dominant]) dominant = band
            val count = counts[dominant]
            if (count > 0) {
                chromaBlue[by * blockWidth + bx] =
                    (blueSums[dominant] / count / (80.0 / 7.0)).roundToInt().coerceIn(-7, 7) + 7
                chromaRed[by * blockWidth + bx] =
                    (redSums[dominant] / count / (80.0 / 7.0)).roundToInt().coerceIn(-7, 7) + 7
            }
        }
        return Dither24Decoder.VectorImage(
            gridWidth = gridWidth,
            gridHeight = gridHeight,
            cellSize = cellSize,
            toneValues = fills,
            layers = layers,
            chromaBlue = chromaBlue,
            chromaRed = chromaRed,
            missingRows = 0,
            receivedRows = BooleanArray(blockHeight) { true },
        )
    }

    private fun preparePixels(
        rgba: ByteArray,
        sourceWidth: Int,
        sourceHeight: Int,
        targetWidth: Int,
        targetHeight: Int,
    ): PixelData {
        val targetRatio = targetWidth.toDouble() / targetHeight
        val sourceRatio = sourceWidth.toDouble() / sourceHeight
        val cropWidth: Double
        val cropHeight: Double
        val cropLeft: Double
        val cropTop: Double
        if (sourceRatio > targetRatio) {
            cropHeight = sourceHeight.toDouble()
            cropWidth = cropHeight * targetRatio
            cropLeft = (sourceWidth - cropWidth) / 2.0
            cropTop = 0.0
        } else {
            cropWidth = sourceWidth.toDouble()
            cropHeight = cropWidth / targetRatio
            cropLeft = 0.0
            cropTop = (sourceHeight - cropHeight) / 2.0
        }
        val count = targetWidth * targetHeight
        val red = FloatArray(count)
        val green = FloatArray(count)
        val blue = FloatArray(count)
        val luminance = FloatArray(count)
        for (y in 0 until targetHeight) {
            val top = cropTop + y * cropHeight / targetHeight
            val bottom = cropTop + (y + 1) * cropHeight / targetHeight
            val y0 = floor(top).toInt().coerceIn(0, sourceHeight - 1)
            val y1 = ceil(bottom).toInt().coerceIn(y0 + 1, sourceHeight)
            for (x in 0 until targetWidth) {
                val left = cropLeft + x * cropWidth / targetWidth
                val right = cropLeft + (x + 1) * cropWidth / targetWidth
                val x0 = floor(left).toInt().coerceIn(0, sourceWidth - 1)
                val x1 = ceil(right).toInt().coerceIn(x0 + 1, sourceWidth)
                var r = 0.0
                var g = 0.0
                var b = 0.0
                var n = 0
                for (sy in y0 until y1) for (sx in x0 until x1) {
                    val offset = (sy * sourceWidth + sx) * 4
                    val alpha = (rgba[offset + 3].toInt() and 0xFF) / 255.0
                    r += (rgba[offset].toInt() and 0xFF) * alpha + 255.0 * (1.0 - alpha)
                    g += (rgba[offset + 1].toInt() and 0xFF) * alpha + 255.0 * (1.0 - alpha)
                    b += (rgba[offset + 2].toInt() and 0xFF) * alpha + 255.0 * (1.0 - alpha)
                    n++
                }
                val index = y * targetWidth + x
                red[index] = (r / n).toFloat()
                green[index] = (g / n).toFloat()
                blue[index] = (b / n).toFloat()
                luminance[index] = 0.299f * red[index] + 0.587f * green[index] + 0.114f * blue[index]
            }
        }
        return PixelData(targetWidth, targetHeight, red, green, blue, luminance)
    }

    private fun boxBlur(values: FloatArray, width: Int, height: Int, radius: Int): FloatArray {
        if (radius <= 0) return values.copyOf()
        val temp = FloatArray(values.size)
        val output = FloatArray(values.size)
        val size = radius * 2 + 1
        for (y in 0 until height) {
            var sum = 0.0
            for (offset in -radius..radius) sum += values[y * width + offset.coerceIn(0, width - 1)]
            for (x in 0 until width) {
                temp[y * width + x] = (sum / size).toFloat()
                sum += values[y * width + min(width - 1, x + radius + 1)] -
                    values[y * width + max(0, x - radius)]
            }
        }
        for (x in 0 until width) {
            var sum = 0.0
            for (offset in -radius..radius) sum += temp[offset.coerceIn(0, height - 1) * width + x]
            for (y in 0 until height) {
                output[y * width + x] = (sum / size).toFloat()
                sum += temp[min(height - 1, y + radius + 1) * width + x] -
                    temp[max(0, y - radius) * width + x]
            }
        }
        return output
    }

    private fun otsu(values: FloatArray): Int {
        if (values.size < 2) return 128
        val histogram = IntArray(256)
        values.forEach { histogram[it.roundToInt().coerceIn(0, 255)]++ }
        val total = values.size.toDouble()
        var sum = 0.0
        for (i in histogram.indices) sum += i * histogram[i]
        var backgroundWeight = 0.0
        var backgroundSum = 0.0
        var bestVariance = 0.0
        var threshold = 128
        for (candidate in 0..255) {
            backgroundWeight += histogram[candidate]
            if (backgroundWeight == 0.0) continue
            val foregroundWeight = total - backgroundWeight
            if (foregroundWeight == 0.0) break
            backgroundSum += candidate * histogram[candidate]
            val meanBackground = backgroundSum / backgroundWeight
            val meanForeground = (sum - backgroundSum) / foregroundWeight
            val variance = backgroundWeight * foregroundWeight *
                (meanBackground - meanForeground) * (meanBackground - meanForeground)
            if (variance > bestVariance) {
                bestVariance = variance
                threshold = candidate
            }
        }
        return threshold
    }

    private fun trace(binary: ByteArray, width: Int, height: Int): List<List<Dither24Decoder.Point>> {
        data class Edge(val x1: Int, val y1: Int, val x2: Int, val y2: Int)
        val edges = ArrayList<Edge>()
        val starts = HashMap<Long, MutableList<Int>>()
        fun foreground(x: Int, y: Int): Boolean =
            x in 0 until width && y in 0 until height && binary[y * width + x].toInt() != 0
        fun add(x1: Int, y1: Int, x2: Int, y2: Int) {
            val index = edges.size
            edges += Edge(x1, y1, x2, y2)
            val key = y1.toLong() * (width + 1) + x1
            starts.getOrPut(key) { ArrayList() }.add(index)
        }
        for (y in 0 until height) for (x in 0 until width) if (foreground(x, y)) {
            if (!foreground(x, y - 1)) add(x, y, x + 1, y)
            if (!foreground(x + 1, y)) add(x + 1, y, x + 1, y + 1)
            if (!foreground(x, y + 1)) add(x + 1, y + 1, x, y + 1)
            if (!foreground(x - 1, y)) add(x, y + 1, x, y)
        }
        val visited = BooleanArray(edges.size)
        val loops = ArrayList<List<Dither24Decoder.Point>>()
        for (start in edges.indices) {
            if (visited[start]) continue
            val points = ArrayList<Dither24Decoder.Point>()
            var current = start
            var guard = 0
            while (!visited[current] && guard++ <= edges.size) {
                visited[current] = true
                val edge = edges[current]
                points += Dither24Decoder.Point(edge.x1, edge.y1)
                val key = edge.y2.toLong() * (width + 1) + edge.x2
                current = starts[key]?.firstOrNull { !visited[it] } ?: -1
                if (current < 0) break
            }
            if (points.size >= 4) loops += points
        }
        return loops
    }

    private fun shrinkLoop(
        points: List<Dither24Decoder.Point>,
        initialTolerance: Double,
    ): List<Dither24Decoder.Point> {
        var tolerance = initialTolerance
        var simplified = points
        while (simplified.size > 90 && tolerance < 256.0) {
            tolerance *= 1.5
            simplified = simplifyClosed(points, tolerance).distinctConsecutive()
        }
        if (simplified.size <= 90) return simplified
        val stride = simplified.size.toDouble() / 90.0
        return List(90) { index -> simplified[(index * stride).toInt()] }.distinctConsecutive()
    }

    private fun simplifyClosed(points: List<Dither24Decoder.Point>, tolerance: Double): List<Dither24Decoder.Point> {
        if (points.size < 4) return points
        val first = points.first()
        var farthest = 1
        var maxDistance = -1.0
        for (index in 1 until points.size) {
            val point = points[index]
            val distance = hypot((point.x - first.x).toDouble(), (point.y - first.y).toDouble())
            if (distance > maxDistance) {
                maxDistance = distance
                farthest = index
            }
        }
        val firstHalf = simplifyOpen(points.subList(0, farthest + 1), tolerance)
        val secondHalf = simplifyOpen(points.subList(farthest, points.size) + first, tolerance)
        return firstHalf + secondHalf.drop(1).dropLast(1)
    }

    private fun simplifyOpen(points: List<Dither24Decoder.Point>, tolerance: Double): List<Dither24Decoder.Point> {
        if (points.size <= 2) return points
        val start = points.first()
        val end = points.last()
        val dx = (end.x - start.x).toDouble()
        val dy = (end.y - start.y).toDouble()
        val length = dx * dx + dy * dy
        var maximum = -1.0
        var split = 0
        for (index in 1 until points.lastIndex) {
            val point = points[index]
            val distance = if (length == 0.0) {
                hypot((point.x - start.x).toDouble(), (point.y - start.y).toDouble())
            } else {
                abs(dy * (point.x - start.x) - dx * (point.y - start.y)) / kotlin.math.sqrt(length)
            }
            if (distance > maximum) {
                maximum = distance
                split = index
            }
        }
        if (maximum <= tolerance) return listOf(start, end)
        val left = simplifyOpen(points.subList(0, split + 1), tolerance)
        val right = simplifyOpen(points.subList(split, points.size), tolerance)
        return left + right.drop(1)
    }

    private fun List<Dither24Decoder.Point>.distinctConsecutive(): List<Dither24Decoder.Point> {
        val result = ArrayList<Dither24Decoder.Point>()
        for (point in this) if (result.lastOrNull() != point) result += point
        if (result.size > 1 && result.first() == result.last()) result.removeAt(result.lastIndex)
        return result
    }

    private fun signedArea(points: List<Dither24Decoder.Point>): Double {
        var area = 0.0
        for (index in points.indices) {
            val current = points[index]
            val next = points[(index + 1) % points.size]
            area += current.x.toDouble() * next.y - next.x.toDouble() * current.y
        }
        return area / 2.0
    }

    private fun polygonArea(points: List<Dither24Decoder.Point>): Double = abs(signedArea(points))

    private fun perimeter(points: List<Dither24Decoder.Point>): Double {
        var length = 0.0
        for (index in points.indices) {
            val a = points[index]
            val b = points[(index + 1) % points.size]
            length += hypot((a.x - b.x).toDouble(), (a.y - b.y).toDouble())
        }
        return length
    }

    private fun selectWithoutOrphanHoles(items: List<Item>): List<Item> {
        return items.filter { item ->
            if (item.signedArea > 0) true
            else {
                val bounds = bounds(item.points)
                items.any { outer ->
                    outer.layer == item.layer && outer.signedArea > 0 &&
                        contains(bounds, bounds(outer.points))
                }
            }
        }
    }

    private data class Bounds(val minX: Int, val minY: Int, val maxX: Int, val maxY: Int)

    private fun bounds(points: List<Dither24Decoder.Point>): Bounds {
        var minX = points.first().x
        var minY = points.first().y
        var maxX = minX
        var maxY = minY
        points.drop(1).forEach {
            minX = min(minX, it.x)
            minY = min(minY, it.y)
            maxX = max(maxX, it.x)
            maxY = max(maxY, it.y)
        }
        return Bounds(minX, minY, maxX, maxY)
    }

    private fun contains(inner: Bounds, outer: Bounds): Boolean =
        inner.minX >= outer.minX && inner.minY >= outer.minY &&
            inner.maxX <= outer.maxX && inner.maxY <= outer.maxY

    private fun bandIndex(value: Float, edges: List<Int>): Int {
        for (band in 0..3) if (value >= edges[band] && value < edges[band + 1]) return band
        return 3
    }
}
