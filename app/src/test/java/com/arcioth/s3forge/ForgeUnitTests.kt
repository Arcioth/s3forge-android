package com.arcioth.s3forge

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ForgeUnitTests {

    @Test
    fun slipEncodeDecodeAndChecksum() {
        val raw = byteArrayOf(0x01, 0xC0.toByte(), 0x42, 0xDB.toByte(), 0x7F)
        val framed = SlipCodec.encode(raw)
        assertEquals(0xC0, framed.first().toInt() and 0xFF)
        assertEquals(0xC0, framed.last().toInt() and 0xFF)
        // Strip outer 0xC0 delimiters and verify exact escape sequences
        val inner = framed.copyOfRange(1, framed.size - 1)
        assertArrayEquals(
            byteArrayOf(0x01, 0xDB.toByte(), 0xDC.toByte(), 0x42, 0xDB.toByte(), 0xDD.toByte(), 0x7F),
            inner
        )
        val decoded = SlipCodec.decodeFrameBody(inner)
        assertArrayEquals(raw, decoded)

        // Espressif XOR checksum seeded with 0xEF
        val chk = SlipCodec.checksum(byteArrayOf(0xAA.toByte(), 0x55))
        assertEquals((0xEF xor 0xAA xor 0x55).toLong(), chk)
    }

    @Test
    fun commandPacketHeaderFormat() {
        val pkt = SlipCodec.buildCommandPacket(cmd = 0x10, payload = byteArrayOf(1, 2, 3), checksum = 0x12345678L)
        assertEquals(11, pkt.size)
        assertEquals(0x00, pkt[0].toInt())
        assertEquals(0x10, pkt[1].toInt())
        assertEquals(0x03, pkt[2].toInt())
        assertEquals(0x00, pkt[3].toInt())
        assertEquals(0x78, pkt[4].toInt() and 0xFF)
        assertEquals(0x56, pkt[5].toInt() and 0xFF)
        assertEquals(0x34, pkt[6].toInt() and 0xFF)
        assertEquals(0x12, pkt[7].toInt() and 0xFF)
    }

    @Test
    fun nvsCrc32AndPartitionGeneration() {
        // Matches Python zlib.crc32(b"hello", 0xffffffff) == 0x0fcdae64
        assertEquals(0x0fcdae64L, BundleAndNvs.nvsCrc32("hello".toByteArray(Charsets.US_ASCII)))

        val img = BundleAndNvs.generateNvsPartition(
            listOf(
                NvsEntryInput("wifi", "ssid", "string", "S3FORGE"),
                NvsEntryInput("cfg", "baud", "u32", "921600")
            ),
            sizeBytes = 0x5000
        )
        assertEquals(0x5000, img.size)
        // Page 0 state = ACTIVE (0xFFFFFFFE LE) and NVS v2 (0xFE)
        assertEquals(0xFE, img[0].toInt() and 0xFF)
        assertEquals(0xFF, img[1].toInt() and 0xFF)
        assertEquals(0xFF, img[2].toInt() and 0xFF)
        assertEquals(0xFF, img[3].toInt() and 0xFF)
        assertEquals(0xFE, img[8].toInt() and 0xFF)
    }

    @Test
    fun zipBundleRoundTripAndMerge() {
        val segs = listOf(
            BinarySegment("bootloader.bin", 0x0L, byteArrayOf(0xE9.toByte(), 0x02, 0x03)),
            BinarySegment("app.bin", 0x10L, byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte()))
        )
        val zip = BundleAndNvs.exportZipBundle(segs)
        val parsed = BundleAndNvs.loadZipBundle(zip)
        assertEquals(2, parsed.size)
        assertEquals("bootloader.bin", parsed[0].name)
        assertEquals(0x0L, parsed[0].offset)
        assertArrayEquals(segs[0].data, parsed[0].data)
        assertEquals("app.bin", parsed[1].name)
        assertEquals(0x10L, parsed[1].offset)
        assertArrayEquals(segs[1].data, parsed[1].data)

        val merged = BundleAndNvs.mergeSegments(parsed)
        assertEquals(0x14, merged.size)
        assertEquals(0xFF, merged[5].toInt() and 0xFF) // 0xFF padding gap
        assertEquals(0xAA, merged[0x10].toInt() and 0xFF)
    }

    @Test
    fun partitionTableBinaryDecoder() {
        val record = ByteArray(64) { 0xFF.toByte() }
        // Entry 0: NVS data partition @ 0x9000 size 0x5000 label "nvs"
        record[0] = 0xAA.toByte()
        record[1] = 0x50.toByte()
        record[2] = 0x01 // data
        record[3] = 0x02 // nvs
        // offset 0x9000 LE
        record[4] = 0x00; record[5] = 0x90.toByte(); record[6] = 0x00; record[7] = 0x00
        // size 0x5000 LE
        record[8] = 0x00; record[9] = 0x50; record[10] = 0x00; record[11] = 0x00
        val label = "nvs".toByteArray(Charsets.UTF_8)
        label.copyInto(record, destinationOffset = 12)
        record[12 + label.size] = 0x00

        val table = BundleAndNvs.parsePartitionTableBin(record)
        assertEquals(1, table.size)
        assertEquals("nvs", table[0].label)
        assertEquals("data", table[0].ptype)
        assertEquals("nvs", table[0].subtype)
        assertEquals("0x9000", table[0].offsetHex)
        assertEquals("20 KB", table[0].sizeHuman)
        assertTrue(table[0].size == 0x5000L)
    }
}
