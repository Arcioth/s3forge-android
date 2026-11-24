package com.arcioth.s3forge

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

data class BinarySegment(
    val name: String,
    val offset: Long,
    val data: ByteArray
)

data class PartitionEntryInfo(
    val label: String,
    val ptype: String,
    val subtype: String,
    val offset: Long,
    val size: Long,
    val offsetHex: String,
    val sizeHuman: String,
    val flags: Long
)

data class NvsEntryInput(
    val namespace: String,
    val key: String,
    val kind: String, // "string", "u8", "i8", "u16", "i16", "u32", "i32"
    val value: String
)

object BundleAndNvs {

    private const val PAGE_SIZE = 4096
    private const val ENTRY_SIZE = 32
    private const val MAX_ENTRIES_PER_PAGE = 126

    fun parseOffset(raw: String): Long {
        val s = raw.trim()
        return when {
            s.startsWith("0x", ignoreCase = true) -> s.substring(2).toLong(16)
            else -> s.toLong(10)
        }
    }

    fun formatSizeHuman(bytes: Long): String {
        return when {
            bytes >= 1024L * 1024L && bytes % (1024L * 1024L) == 0L -> "${bytes / (1024L * 1024L)} MB"
            bytes >= 1024L && bytes % 1024L == 0L -> "${bytes / 1024L} KB"
            bytes >= 1024L * 1024L -> String.format("%.2f MB", bytes.toDouble() / (1024.0 * 1024.0))
            else -> "$bytes B"
        }
    }

    /**
     * Load a `.zip` bundle containing `partitions.csv` + binary images
     * (compatible with `hanhdt/esp32-flash-tool` and `s3forge`).
     */
    fun loadZipBundle(zipBytes: ByteArray): List<BinarySegment> {
        var csvText: String? = null
        val files = linkedMapOf<String, ByteArray>()

        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                if (!entry.isDirectory) {
                    val norm = entry.name.replace('\\', '/')
                    val base = norm.substringAfterLast('/')
                    val bytes = zis.readBytes()
                    if (base.equals("partitions.csv", ignoreCase = true)) {
                        csvText = bytes.toString(Charsets.UTF_8)
                    } else {
                        files[norm] = bytes
                    }
                }
                zis.closeEntry()
            }
        }

        val csv = csvText ?: throw IllegalArgumentException("ZIP bundle is missing partitions.csv")
        val segments = mutableListOf<BinarySegment>()

        val lines = csv.lines()
        for ((idx, raw) in lines.withIndex()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith('#')) continue
            val cols = line.split(',').map { it.trim() }
            if (idx == 0 && cols.any { it.equals("offset", ignoreCase = true) }) continue

            val (name, offStr) = when {
                cols.size >= 3 -> cols[1] to cols[2]
                cols.size == 2 -> cols[0] to cols[1]
                else -> throw IllegalArgumentException("Invalid partitions.csv row ${idx + 1}: '$line'")
            }

            val offset = parseOffset(offStr)
            val matched = files.entries.firstOrNull { (path, _) ->
                val base = path.substringAfterLast('/')
                path.equals(name, ignoreCase = true) || base.equals(name, ignoreCase = true)
            } ?: throw IllegalArgumentException("Missing binary '$name' referenced in partitions.csv")

            segments.add(BinarySegment(name = name, offset = offset, data = matched.value))
        }

        if (segments.isEmpty()) {
            throw IllegalArgumentException("No flash segments found in partitions.csv")
        }
        return segments.sortedBy { it.offset }
    }

    /** Export flash segments into a portable `.zip` bundle with `partitions.csv`. */
    fun exportZipBundle(segments: List<BinarySegment>): ByteArray {
        require(segments.isNotEmpty()) { "Cannot export an empty bundle" }
        val sorted = segments.sortedBy { it.offset }

        val csv = buildString {
            append("id,name,offset\n")
            sorted.forEachIndexed { idx, seg ->
                append("${idx + 1},${seg.name},0x${seg.offset.toString(16)}\n")
            }
        }

        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("partitions.csv"))
            zos.write(csv.toByteArray(Charsets.UTF_8))
            zos.closeEntry()

            for (seg in sorted) {
                zos.putNextEntry(ZipEntry(seg.name))
                zos.write(seg.data)
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    /** Merge multiple offset-pinned binaries into one contiguous `0x0`-anchored image padded with `0xFF`. */
    fun mergeSegments(segments: List<BinarySegment>): ByteArray {
        require(segments.isNotEmpty()) { "No segments to merge" }
        val sorted = segments.sortedBy { it.offset }
        for (i in 0 until sorted.size - 1) {
            val a = sorted[i]
            val b = sorted[i + 1]
            val endA = a.offset + a.data.size.toLong()
            if (endA > b.offset) {
                throw IllegalArgumentException(
                    "Segment overlap: '${a.name}' ends at 0x${endA.toString(16)}, '${b.name}' starts at 0x${b.offset.toString(16)}"
                )
            }
        }
        val totalLen = sorted.maxOf { (it.offset + it.data.size).toInt() }
        val merged = ByteArray(totalLen) { 0xFF.toByte() }
        for (seg in sorted) {
            seg.data.copyInto(merged, destinationOffset = seg.offset.toInt())
        }
        return merged
    }

    /** Decode ESP-IDF binary partition table (`0xAA 0x50` 32-byte entries read from flash `0x8000`). */
    fun parsePartitionTableBin(data: ByteArray): List<PartitionEntryInfo> {
        val out = mutableListOf<PartitionEntryInfo>()
        var off = 0
        while (off + 32 <= data.size) {
            if ((data[off].toInt() and 0xFF) != 0xAA || (data[off + 1].toInt() and 0xFF) != 0x50) {
                break
            }
            val ptypeRaw = data[off + 2].toInt() and 0xFF
            val subtypeRaw = data[off + 3].toInt() and 0xFF
            val partOffset = readLeU32(data, off + 4)
            val partSize = readLeU32(data, off + 8)
            val labelBytes = data.copyOfRange(off + 12, off + 28)
            val labelEnd = labelBytes.indexOfFirst { (it.toInt() and 0xFF) == 0 || (it.toInt() and 0xFF) == 0xFF }
                .let { if (it < 0) 16 else it }
            val label = String(labelBytes, 0, labelEnd, Charsets.UTF_8)
            val flags = readLeU32(data, off + 28)

            val ptype = when (ptypeRaw) {
                0x00 -> "app"
                0x01 -> "data"
                else -> "0x%02x".format(ptypeRaw)
            }
            val subtype = when {
                ptypeRaw == 0x00 && subtypeRaw == 0x00 -> "factory"
                ptypeRaw == 0x00 && subtypeRaw in 0x10..0x1f -> "ota_${subtypeRaw - 0x10}"
                ptypeRaw == 0x00 && subtypeRaw == 0x20 -> "test"
                ptypeRaw == 0x01 && subtypeRaw == 0x00 -> "ota"
                ptypeRaw == 0x01 && subtypeRaw == 0x01 -> "phy"
                ptypeRaw == 0x01 && subtypeRaw == 0x02 -> "nvs"
                ptypeRaw == 0x01 && subtypeRaw == 0x03 -> "coredump"
                ptypeRaw == 0x01 && subtypeRaw == 0x04 -> "nvs_keys"
                ptypeRaw == 0x01 && subtypeRaw == 0x81 -> "fat"
                ptypeRaw == 0x01 && subtypeRaw == 0x82 -> "spiffs"
                ptypeRaw == 0x01 && subtypeRaw == 0x83 -> "littlefs"
                else -> "0x%02x".format(subtypeRaw)
            }

            out.add(
                PartitionEntryInfo(
                    label = label,
                    ptype = ptype,
                    subtype = subtype,
                    offset = partOffset,
                    size = partSize,
                    offsetHex = "0x${partOffset.toString(16)}",
                    sizeHuman = formatSizeHuman(partSize),
                    flags = flags
                )
            )
            off += 32
        }
        return out
    }

    /** ESP-IDF NVS IEEE CRC32 seeded with `0xFFFFFFFF` (`zlib.crc32(data, 0xffffffff)`). */
    fun nvsCrc32(data: ByteArray, from: Int = 0, to: Int = data.size): Long {
        var crc = 0x0000_0000L
        for (i in from until to) {
            crc = crc xor (data[i].toLong() and 0xFFL)
            for (bit in 0 until 8) {
                crc = if ((crc and 1L) != 0L) (crc ushr 1) xor 0xEDB88320L else (crc ushr 1)
            }
        }
        return (crc xor 0xFFFF_FFFFL) and 0xFFFF_FFFFL
    }

    /** Generate a valid ESP-IDF NVS v2 partition image (e.g. `0x5000` = 20 KB @ `0x9000`). */
    fun generateNvsPartition(entries: List<NvsEntryInput>, sizeBytes: Int = 0x5000): ByteArray {
        require(sizeBytes >= PAGE_SIZE * 3 && sizeBytes % PAGE_SIZE == 0) {
            "NVS partition size must be a multiple of 4096 bytes and >= 12288 bytes"
        }
        val maxPages = sizeBytes / PAGE_SIZE
        val pages = mutableListOf(initNvsPage(0L))
        var slot = 0
        val nsMap = linkedMapOf<String, Int>()
        var nextNsId = 1

        fun allocSlots(needed: Int): Pair<Int, Int> {
            require(needed <= MAX_ENTRIES_PER_PAGE) { "NVS value too large for single page" }
            if (slot + needed > MAX_ENTRIES_PER_PAGE) {
                require(pages.size < maxPages - 1) { "NVS entries exceed allocated partition capacity" }
                pages.add(initNvsPage(pages.size.toLong()))
                slot = 0
            }
            val pIdx = pages.size - 1
            val sIdx = slot
            slot += needed
            return pIdx to sIdx
        }

        for (item in entries) {
            val nsId = nsMap[item.namespace] ?: run {
                require(nextNsId < 255) { "Too many NVS namespaces (max 254)" }
                val id = nextNsId++
                nsMap[item.namespace] = id

                val (pIdx, sIdx) = allocSlots(1)
                val page = pages[pIdx]
                val off = 64 + sIdx * ENTRY_SIZE
                page[off + 0] = 0
                page[off + 1] = 0x01 // U8
                page[off + 2] = 1
                page[off + 3] = 0xFF.toByte()
                writeNvsKey(page, off + 8, item.namespace)
                page[off + 24] = id.toByte()
                finalizeEntryCrc(page, off)
                setEntryWritten(page, sIdx)
                id
            }

            if (item.kind.equals("string", ignoreCase = true)) {
                val strBytes = item.value.toByteArray(Charsets.UTF_8)
                val payload = ByteArray(strBytes.size + 1)
                strBytes.copyInto(payload)
                val dataSlots = (payload.size + ENTRY_SIZE - 1) / ENTRY_SIZE
                val span = 1 + dataSlots
                val (pIdx, sIdx) = allocSlots(span)
                val page = pages[pIdx]
                val hdrOff = 64 + sIdx * ENTRY_SIZE
                page[hdrOff + 0] = nsId.toByte()
                page[hdrOff + 1] = 0x21 // SZ
                page[hdrOff + 2] = span.toByte()
                page[hdrOff + 3] = 0xFF.toByte()
                writeNvsKey(page, hdrOff + 8, item.key)
                writeLeU16(page, hdrOff + 24, payload.size)
                writeLeU16(page, hdrOff + 26, 0xFFFF)
                writeLeU32(page, hdrOff + 28, nvsCrc32(payload))
                finalizeEntryCrc(page, hdrOff)
                setEntryWritten(page, sIdx)

                for (chunkI in 0 until dataSlots) {
                    val curSlot = sIdx + 1 + chunkI
                    val slotOff = 64 + curSlot * ENTRY_SIZE
                    val srcStart = chunkI * ENTRY_SIZE
                    val srcEnd = minOf(srcStart + ENTRY_SIZE, payload.size)
                    payload.copyInto(page, destinationOffset = slotOff, startIndex = srcStart, endIndex = srcEnd)
                    setEntryWritten(page, curSlot)
                }
            } else {
                val (pIdx, sIdx) = allocSlots(1)
                val page = pages[pIdx]
                val off = 64 + sIdx * ENTRY_SIZE
                page[off + 0] = nsId.toByte()
                page[off + 2] = 1
                page[off + 3] = 0xFF.toByte()
                writeNvsKey(page, off + 8, item.key)
                val v = item.value.trim()
                when (item.kind.lowercase()) {
                    "u8" -> {
                        page[off + 1] = 0x01
                        page[off + 24] = v.toInt().also { require(it in 0..255) }.toByte()
                    }
                    "i8" -> {
                        page[off + 1] = 0x11
                        page[off + 24] = v.toByte()
                    }
                    "u16" -> {
                        page[off + 1] = 0x02
                        writeLeU16(page, off + 24, v.toInt().also { require(it in 0..65535) })
                    }
                    "i16" -> {
                        page[off + 1] = 0x12
                        writeLeU16(page, off + 24, v.toShort().toInt() and 0xFFFF)
                    }
                    "u32" -> {
                        page[off + 1] = 0x04
                        writeLeU32(page, off + 24, v.toLong().also { require(it in 0L..0xFFFF_FFFFL) })
                    }
                    "i32" -> {
                        page[off + 1] = 0x14
                        writeLeU32(page, off + 24, v.toInt().toLong() and 0xFFFF_FFFFL)
                    }
                    else -> throw IllegalArgumentException("Unsupported NVS kind '${item.kind}'")
                }
                finalizeEntryCrc(page, off)
                setEntryWritten(page, sIdx)
            }
        }

        val out = ByteArray(sizeBytes) { 0xFF.toByte() }
        pages.forEachIndexed { i, p -> p.copyInto(out, destinationOffset = i * PAGE_SIZE) }
        return out
    }

    private fun initNvsPage(seqNo: Long): ByteArray {
        val page = ByteArray(PAGE_SIZE) { 0xFF.toByte() }
        writeLeU32(page, 0, 0xFFFF_FFFEL) // ACTIVE
        writeLeU32(page, 4, seqNo)
        page[8] = 0xFE.toByte() // NVS v2
        val hdrCrc = nvsCrc32(page, 4, 28)
        writeLeU32(page, 28, hdrCrc)
        return page
    }

    private fun setEntryWritten(page: ByteArray, slot: Int) {
        val bitIdx = slot * 2
        val byteIdx = 32 + bitIdx / 8
        val shift = bitIdx % 8
        page[byteIdx] = (page[byteIdx].toInt() and (1 shl shift).inv()).toByte()
    }

    private fun writeNvsKey(dst: ByteArray, off: Int, key: String) {
        val bytes = key.toByteArray(Charsets.UTF_8)
        require(bytes.isNotEmpty() && bytes.size <= 15) { "NVS key '$key' must be 1..15 bytes" }
        dst.fill(0, off, off + 16)
        bytes.copyInto(dst, destinationOffset = off)
    }

    private fun finalizeEntryCrc(page: ByteArray, off: Int) {
        val buf = ByteArray(28)
        page.copyInto(buf, destinationOffset = 0, startIndex = off, endIndex = off + 4)
        page.copyInto(buf, destinationOffset = 4, startIndex = off + 8, endIndex = off + 32)
        val crc = nvsCrc32(buf)
        writeLeU32(page, off + 4, crc)
    }

    private fun readLeU32(buf: ByteArray, off: Int): Long {
        return (buf[off].toLong() and 0xFFL) or
            ((buf[off + 1].toLong() and 0xFFL) shl 8) or
            ((buf[off + 2].toLong() and 0xFFL) shl 16) or
            ((buf[off + 3].toLong() and 0xFFL) shl 24)
    }

    private fun writeLeU16(buf: ByteArray, off: Int, v: Int) {
        buf[off] = (v and 0xFF).toByte()
        buf[off + 1] = ((v ushr 8) and 0xFF).toByte()
    }

    private fun writeLeU32(buf: ByteArray, off: Int, v: Long) {
        buf[off] = (v and 0xFFL).toByte()
        buf[off + 1] = ((v ushr 8) and 0xFFL).toByte()
        buf[off + 2] = ((v ushr 16) and 0xFFL).toByte()
        buf[off + 3] = ((v ushr 24) and 0xFFL).toByte()
    }
}
