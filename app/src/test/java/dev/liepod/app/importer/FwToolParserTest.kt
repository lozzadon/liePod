package dev.liepod.app.importer

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class FwToolParserTest {

    @Test
    fun readsDirectoryWith1000BiasAndReversedFourcc() {
        val rsrcPayload = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val rsrcImage = build8702Image(
            format = 0x00,
            payload = rsrcPayload,
            footer = byteArrayOf(0xAA.toByte(), 0xBB.toByte()),
            sha1Seed = 0x10,
        )
        val ososPayload = ByteArray(0x1000) { (it and 0xFF).toByte() }
        val ososImage = build8702Image(
            format = 0x03,
            payload = ososPayload,
            footer = ByteArray(0x20) { 0x55 },
            sha1Seed = 0x20,
        )

        val container = buildContainer(
            dirOffset = 0x0000,
            imageBase = 0x1000,
            entries = listOf(
                SyntheticEntry(dev = "dskr", type = "osos", id = 1, rawDevOffset = 0x200, length = ososImage.size - 0x1000, addr = 0x08000000, blob = ososImage),
                SyntheticEntry(dev = "dskr", type = "rsrc", id = 2, rawDevOffset = 0x1C00, length = rsrcImage.size, addr = 0x09000000, blob = rsrcImage),
            ),
        )

        val dir = FwToolParser.readDirectory(container)
        assertEquals(0x1000, dir.dirBase)
        assertEquals(0x1000, dir.imageBase)
        assertEquals(2, dir.entries.size)

        val ososEntry = dir.entries[0]
        assertEquals("dskr", ososEntry.dev)
        assertEquals("osos", ososEntry.type)
        assertEquals(0x200L, ososEntry.rawDevOffset)
        assertEquals(0x1200L, ososEntry.devOffset)
        assertEquals(0x08000000L, ososEntry.addr)

        val rsrcEntry = dir.entries[1]
        assertEquals("dskr", rsrcEntry.dev)
        assertEquals("rsrc", rsrcEntry.type)
        assertEquals(0x1C00L, rsrcEntry.rawDevOffset)
        assertEquals(0x2C00L, rsrcEntry.devOffset)
        assertEquals(0x09000000L, rsrcEntry.addr)

        val extractedOsos = FwToolParser.extractImage(container, ososEntry)
        assertArrayEquals(ososImage, extractedOsos)
        val ososHdr = FwToolParser.parseImageHeader(extractedOsos)
        assertEquals("8702", ososHdr.magic)
        assertEquals("1.0", ososHdr.version)
        assertEquals(0x03, ososHdr.format)
        assertTrue(ososHdr.encrypted)
        assertTrue(ososHdr.check().isEmpty())
        assertArrayEquals(ososPayload, FwToolParser.extractPayload(extractedOsos))

        val extractedRsrc = FwToolParser.extractResourceImage(container)
        assertArrayEquals(rsrcImage, extractedRsrc)
        val rsrcHdr = FwToolParser.parseImageHeader(extractedRsrc)
        assertEquals(0x00, rsrcHdr.format)
        assertFalse(rsrcHdr.encrypted)
        assertTrue(rsrcHdr.check().isEmpty())
        assertArrayEquals(rsrcPayload, FwToolParser.extractPayload(extractedRsrc))
    }

    @Test
    fun readsDirectoryWith0200Bias() {
        val rsrcRaw = ByteArray(0x40) { (it * 3).toByte() }
        val container = buildContainer(
            dirOffset = 0x200,
            imageBase = 0x200,
            entries = listOf(
                SyntheticEntry(dev = "dskr", type = "rsrc", id = 0, rawDevOffset = 0x400, length = rsrcRaw.size, addr = 0x0, blob = rsrcRaw),
            ),
        )

        val dir = FwToolParser.readDirectory(container)
        assertEquals(0x400, dir.dirBase)
        assertEquals(0x200, dir.imageBase)
        assertArrayEquals(rsrcRaw, FwToolParser.extractResourceImage(container))
    }

    @Test
    fun readsDirectoryViaFallbackScanWhenKnownDeltasMiss() {
        val rsrcRaw = ByteArray(0x80) { 0x42 }
        val container = buildContainer(
            dirOffset = 0x100,
            imageBase = 0x1300, // directory sits at 0x1400, outside (0x1000, 0x200, 0x0) deltas
            entries = listOf(
                SyntheticEntry(dev = "dskr", type = "rsrc", id = 0, rawDevOffset = 0x300, length = rsrcRaw.size, addr = 0x0, blob = rsrcRaw),
            ),
        )

        val dir = FwToolParser.readDirectory(container)
        assertEquals(0x1400, dir.dirBase)
        assertEquals(0x1300, dir.imageBase)
        assertArrayEquals(rsrcRaw, FwToolParser.extractResourceImage(container))
    }

    @Test
    fun rejectsMissingMagicAndMissingRsrc() {
        try {
            FwToolParser.readDirectory(ByteArray(0x2000))
            fail("Expected IllegalArgumentException for missing ]ih[ magic")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains("]ih["))
        }

        val ososOnly = ByteArray(0x100) { 0x11 }
        val container = buildContainer(
            dirOffset = 0x0,
            imageBase = 0x1000,
            entries = listOf(
                SyntheticEntry(dev = "dskr", type = "osos", id = 1, rawDevOffset = 0x200, length = ososOnly.size, addr = 0x08000000, blob = ososOnly),
            ),
        )
        try {
            FwToolParser.extractResourceImage(container)
            fail("Expected IllegalArgumentException when rsrc entry is absent")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains("rsrc"))
        }
    }

    @Test
    fun locatesResourceImageFromFileMatchingInMemoryExtraction() {
        val rsrcImage = build8702Image(
            format = 0x00,
            payload = ByteArray(0x180) { (it * 5 and 0xFF).toByte() },
            footer = ByteArray(0x20),
        )
        val container = buildContainer(
            dirOffset = 0,
            imageBase = 0x1000,
            entries = listOf(
                SyntheticEntry(dev = "dskr", type = "rsrc", id = 1, rawDevOffset = 0x200, length = rsrcImage.size, addr = 0x0, blob = rsrcImage),
            ),
        )
        val fwFile = java.io.File.createTempFile("fwtool-test-", ".bin")
        try {
            fwFile.writeBytes(container)
            val span = FwToolParser.locateResourceImage(fwFile)
            assertEquals("rsrc", span.entry.type)
            assertEquals(0x1200L, span.offset)
            assertEquals(rsrcImage.size.toLong(), span.size)
            assertEquals(0x00, span.header?.format)
            assertFalse(span.header?.encrypted ?: true)
        } finally {
            fwFile.delete()
        }
    }

    companion object {
        internal data class SyntheticEntry(
            val dev: String,
            val type: String,
            val id: Int,
            val rawDevOffset: Int,
            val length: Int,
            val addr: Int,
            val blob: ByteArray,
        )

        internal fun build8702Image(
            format: Int,
            payload: ByteArray,
            footer: ByteArray = ByteArray(0),
            sha1Seed: Int = 1,
        ): ByteArray {
            val hdrSize = 0x800
            val footerOffset = payload.size
            val bodySize = footerOffset + footer.size
            val out = ByteArray(hdrSize + bodySize)
            val buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
            System.arraycopy("87021.0".toByteArray(Charsets.US_ASCII), 0, out, 0, 7)
            out[7] = format.toByte()
            buf.putInt(0x08, 0)
            buf.putInt(0x0C, payload.size)
            buf.putInt(0x10, bodySize)
            buf.putInt(0x14, footerOffset)
            buf.putInt(0x18, footer.size)
            for (i in 0 until 20) {
                out[0x40 + i] = (sha1Seed + i).toByte()
            }
            System.arraycopy(payload, 0, out, hdrSize, payload.size)
            System.arraycopy(footer, 0, out, hdrSize + footerOffset, footer.size)
            return out
        }

        internal fun buildContainer(
            dirOffset: Int,
            imageBase: Int,
            entries: List<SyntheticEntry>,
        ): ByteArray {
            val dirBase = dirOffset + imageBase
            val maxEnd = entries.maxOfOrNull { it.rawDevOffset + imageBase + it.blob.size } ?: (dirBase + 0x100)
            val totalSize = maxOf(dirBase + (entries.size + 1) * 40, maxEnd)
            val out = ByteArray(totalSize)
            val buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
            System.arraycopy("]ih[".toByteArray(Charsets.US_ASCII), 0, out, 0x100, 4)
            buf.putInt(0x104, dirOffset)

            entries.forEachIndexed { idx, entry ->
                val off = dirBase + idx * 40
                System.arraycopy(entry.dev.reversed().toByteArray(Charsets.US_ASCII), 0, out, off, 4)
                System.arraycopy(entry.type.reversed().toByteArray(Charsets.US_ASCII), 0, out, off + 4, 4)
                buf.putInt(off + 8, entry.id)
                buf.putInt(off + 12, entry.rawDevOffset)
                buf.putInt(off + 16, entry.length)
                buf.putInt(off + 20, entry.addr)
                buf.putInt(off + 24, 0)
                buf.putInt(off + 28, 0x1234)
                buf.putInt(off + 32, 1)
                buf.putInt(off + 36, entry.addr)

                val dataOff = entry.rawDevOffset + imageBase
                System.arraycopy(entry.blob, 0, out, dataOff, entry.blob.size)
            }
            return out
        }
    }
}
