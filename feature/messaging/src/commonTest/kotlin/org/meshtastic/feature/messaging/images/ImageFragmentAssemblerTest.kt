package org.meshtastic.feature.messaging.images

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class ImageFragmentAssemblerTest {

    @Test
    fun reconstructsImageFromFragments() {
        val original = ByteArray(768) { it.toByte() }
        val fragments = ImageFragmenter.split(123, original)
        val assembler = ImageFragmentAssembler()

        var result: ByteArray? = null

        fragments.forEach {
            result = assembler.add(it)
        }

        assertContentEquals(original, result)
    }

    @Test
    fun handlesOutOfOrderFragments() {
        val original = ByteArray(768) { it.toByte() }
        val fragments = ImageFragmenter.split(123, original)
        val assembler = ImageFragmentAssembler()

        var result: ByteArray? = null

        fragments.reversed().forEach {
            result = assembler.add(it)
        }

        assertContentEquals(original, result)
    }

    @Test
    fun ignoresDuplicateFragments() {
        val fragments = ImageFragmenter.split(123, ByteArray(256) { it.toByte() })
        val assembler = ImageFragmentAssembler()

        assertNull(assembler.add(fragments[0]))
        assertNull(assembler.add(fragments[0]))

        val result = assembler.add(fragments[1])

        assertContentEquals(
            ByteArray(256) { it.toByte() },
            result,
        )
    }

    @Test
    fun rejectsConflictingDuplicateFragments() {
        val assembler = ImageFragmentAssembler()
        val fragment = ImageFragment(1, 0, 2, byteArrayOf(1, 2))

        assembler.add(fragment)

        assertFailsWith<IllegalArgumentException> {
            assembler.add(fragment.copy(data = byteArrayOf(3, 4)))
        }
    }

    @Test
    fun rejectsInconsistentFragmentCount() {
        val assembler = ImageFragmentAssembler()

        assembler.add(ImageFragment(1, 0, 2, byteArrayOf(1)))

        assertFailsWith<IllegalArgumentException> {
            assembler.add(ImageFragment(1, 1, 3, byteArrayOf(2)))
        }
    }

    @Test
    fun rejectsInvalidFragmentIndex() {
        val assembler = ImageFragmentAssembler()

        assertFailsWith<IllegalArgumentException> {
            assembler.add(ImageFragment(1, 2, 2, byteArrayOf(1)))
        }
    }
    @Test
    fun removesExpiredAssemblies() {
        val assembler = ImageFragmentAssembler(
            timeout = kotlin.time.Duration.ZERO,
        )

        assembler.add(
            ImageFragment(1, 0, 2, byteArrayOf(1)),
        )

        assertEquals(1, assembler.cleanupExpired())
        assertEquals(0, assembler.cleanupExpired())
    }
    @Test
    fun reportsImageReceiveProgress() {
        val assembler = ImageFragmentAssembler()
        val fragments = ImageFragmenter.split(123, ByteArray(768))

        assembler.add(fragments[0])
        assembler.add(fragments[2])
        assembler.add(fragments[4])

        val progress = assembler.getProgress(123)

        assertEquals(3, progress?.receivedFragments)
        assertEquals(6, progress?.totalFragments)
        assertEquals(50, progress?.progressPercent)
        assertEquals(
            listOf(1, 3, 5),
            progress?.missingFragmentIndices,
        )
    }

    @Test
    fun returnsNullForUnknownImageProgress() {
        val assembler = ImageFragmentAssembler()

        assertEquals(null, assembler.getProgress(999))
    }

    @Test
    fun rejectsImageWithInvalidCrc32() {
        val original = ByteArray(256) { it.toByte() }
        val fragments = ImageFragmenter.split(123, original).toMutableList()
        val assembler = ImageFragmentAssembler()

        fragments[1] = fragments[1].copy(
            data = fragments[1].data.copyOf().also {
                it[0] = (it[0].toInt() xor 1).toByte()
            },
        )

        assertFailsWith<IllegalArgumentException> {
            fragments.forEach { assembler.add(it) }
        }

        assertNull(assembler.getProgress(123))
    }

    @Test
    fun rejectsFragmentsWithInconsistentCrc32() {
        val fragments = ImageFragmenter.split(
            123,
            ByteArray(256) { it.toByte() },
        )
        val assembler = ImageFragmentAssembler()

        assembler.add(fragments[0])

        assertFailsWith<IllegalArgumentException> {
            assembler.add(
                fragments[1].copy(
                    crc32 = fragments[1].crc32!! xor 1L,
                ),
            )
        }
    }
}
