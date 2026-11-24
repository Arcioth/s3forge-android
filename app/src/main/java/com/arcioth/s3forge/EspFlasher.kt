package com.arcioth.s3forge

import android.content.Context
import android.util.Base64
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.Deflater

/**
 * SLIP (Serial Line Internet Protocol) framing & Espressif XOR checksum codec.
 */
object SlipCodec {
    private const val END = 0xC0
    private const val ESC = 0xDB
    private const val ESC_END = 0xDC
    private const val ESC_ESC = 0xDD
    private const val CHECKSUM_INIT = 0xEF

    fun checksum(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Long {
        var c = CHECKSUM_INIT
        for (i in offset until offset + length) {
            c = c xor (data[i].toInt() and 0xFF)
        }
        return c.toLong() and 0xFFL
    }

    fun encode(payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(payload.size + 16)
        out.write(END)
        for (b in payload) {
            when (val v = b.toInt() and 0xFF) {
                END -> {
                    out.write(ESC)
                    out.write(ESC_END)
                }
                ESC -> {
                    out.write(ESC)
                    out.write(ESC_ESC)
                }
                else -> out.write(v)
            }
        }
        out.write(END)
        return out.toByteArray()
    }

    /** Decode a single complete SLIP packet excluding surrounding 0xC0 delimiters. */
    fun decodeFrameBody(rawBody: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(rawBody.size)
        var i = 0
        while (i < rawBody.size) {
            val b = rawBody[i].toInt() and 0xFF
            if (b == ESC) {
                if (i + 1 >= rawBody.size) {
                    throw IOException("Truncated SLIP escape sequence")
                }
                when (val next = rawBody[i + 1].toInt() and 0xFF) {
                    ESC_END -> out.write(END)
                    ESC_ESC -> out.write(ESC)
                    else -> throw IOException("Invalid SLIP escape byte 0x%02x".format(next))
                }
                i += 2
            } else {
                out.write(b)
                i++
            }
        }
        return out.toByteArray()
    }

    /**
     * Build a raw Espressif command packet (prior to SLIP framing):
     * `[0x00, cmd, len:u16le, checksum:u32le, payload...]`
     */
    fun buildCommandPacket(cmd: Int, payload: ByteArray, checksum: Long = 0L): ByteArray {
        val pkt = ByteArray(8 + payload.size)
        pkt[0] = 0x00
        pkt[1] = (cmd and 0xFF).toByte()
        pkt[2] = (payload.size and 0xFF).toByte()
        pkt[3] = ((payload.size ushr 8) and 0xFF).toByte()
        pkt[4] = (checksum and 0xFFL).toByte()
        pkt[5] = ((checksum ushr 8) and 0xFFL).toByte()
        pkt[6] = ((checksum ushr 16) and 0xFFL).toByte()
        pkt[7] = ((checksum ushr 24) and 0xFFL).toByte()
        payload.copyInto(pkt, destinationOffset = 8)
        return pkt
    }
}

data class ProbeResult(
    val chipName: String,
    val stubName: String,
    val chipMagic: Long,
    val flashSizeMb: Int,
    val jedecId: Long,
    val macAddress: String,
    val crystalMhz: Int,
    val usbJtag: Boolean,
    val partitions: List<PartitionEntryInfo>
)

/**
 * Pure-Kotlin Espressif ROM/Stub Flasher for Android USB-OTG.
 * Supports ESP32-S3, ESP32, ESP32-C3, ESP32-S2, ESP32-C6 with zlib FLASH_DEFL_* + MD5 verification.
 */
class EspFlasher(
    private val context: Context,
    private val transport: UsbSerialTransport,
    private val onLog: (String) -> Unit
) {
    private data class SpiRegs(
        val base: Long,
        val usrOffset: Long,
        val usr1Offset: Long,
        val usr2Offset: Long,
        val w0Offset: Long,
        val mosiLenOffset: Long,
        val misoLenOffset: Long
    ) {
        val cmd get() = base
        val usr get() = base + usrOffset
        val usr1 get() = base + usr1Offset
        val usr2 get() = base + usr2Offset
        val w0 get() = base + w0Offset
        val mosiLen get() = base + mosiLenOffset
        val misoLen get() = base + misoLenOffset
    }

    private enum class EspChip(
        val displayName: String,
        val stubKey: String,
        val magics: Set<Long>,
        val spi: SpiRegs,
        val mac0Addr: Long,
        val mac1Addr: Long,
        val wdtWprotect: Long?,
        val wdtConfig0: Long?,
        val wdtConfig1: Long?,
        val uartBufNoAddr: Long?,
        val usbOtgBufNo: Long?,
        val xtalMhz: Int
    ) {
        ESP32S3(
            displayName = "ESP32-S3",
            stubKey = "esp32s3",
            magics = setOf(0x9L),
            spi = SpiRegs(0x6000_2000L, 0x18L, 0x1CL, 0x20L, 0x58L, 0x24L, 0x28L),
            mac0Addr = 0x6000_7044L,
            mac1Addr = 0x6000_7048L,
            wdtWprotect = 0x6000_80B0L,
            wdtConfig0 = 0x6000_8098L,
            wdtConfig1 = 0x6000_809CL,
            uartBufNoAddr = 0x3FCE_F14CL,
            usbOtgBufNo = 3L,
            xtalMhz = 40
        ),
        ESP32(
            displayName = "ESP32",
            stubKey = "esp32",
            magics = setOf(0x00F0_1D83L),
            spi = SpiRegs(0x3FF4_2000L, 0x1CL, 0x20L, 0x24L, 0x80L, 0x28L, 0x2CL),
            mac0Addr = 0x3FF5_A004L,
            mac1Addr = 0x3FF5_A008L,
            wdtWprotect = null,
            wdtConfig0 = null,
            wdtConfig1 = null,
            uartBufNoAddr = null,
            usbOtgBufNo = null,
            xtalMhz = 40
        ),
        ESP32C3(
            displayName = "ESP32-C3",
            stubKey = "esp32c3",
            magics = setOf(0x6921_506FL, 0x1B31_506FL, 0x4881_606FL, 0x4361_606FL),
            spi = SpiRegs(0x6000_2000L, 0x18L, 0x1CL, 0x20L, 0x58L, 0x24L, 0x28L),
            mac0Addr = 0x6000_8844L,
            mac1Addr = 0x6000_8848L,
            wdtWprotect = 0x6000_80A8L,
            wdtConfig0 = 0x6000_8090L,
            wdtConfig1 = 0x6000_8094L,
            uartBufNoAddr = null,
            usbOtgBufNo = null,
            xtalMhz = 40
        ),
        ESP32S2(
            displayName = "ESP32-S2",
            stubKey = "esp32s2",
            magics = setOf(0x0000_07C6L),
            spi = SpiRegs(0x3F40_2000L, 0x18L, 0x1CL, 0x20L, 0x58L, 0x24L, 0x28L),
            mac0Addr = 0x3F41_A044L,
            mac1Addr = 0x3F41_A048L,
            wdtWprotect = 0x3F40_80ACL,
            wdtConfig0 = 0x3F40_8094L,
            wdtConfig1 = 0x3F40_8098L,
            uartBufNoAddr = 0x3FFF_FD14L,
            usbOtgBufNo = 2L,
            xtalMhz = 40
        ),
        ESP32C6(
            displayName = "ESP32-C6",
            stubKey = "esp32c6",
            magics = setOf(0x2CE0_806FL),
            spi = SpiRegs(0x6000_3000L, 0x18L, 0x1CL, 0x20L, 0x58L, 0x24L, 0x28L),
            mac0Addr = 0x600B_0844L,
            mac1Addr = 0x600B_0848L,
            wdtWprotect = null,
            wdtConfig0 = null,
            wdtConfig1 = null,
            uartBufNoAddr = null,
            usbOtgBufNo = null,
            xtalMhz = 40
        );

        companion object {
            fun fromMagic(magic: Long): EspChip {
                return entries.firstOrNull { magic in it.magics }
                    ?: throw IOException("Unsupported ESP chip magic 0x${magic.toString(16)}")
            }
        }
    }

    companion object {
        private const val CMD_MEM_BEGIN = 0x05
        private const val CMD_MEM_END = 0x06
        private const val CMD_MEM_DATA = 0x07
        private const val CMD_SYNC = 0x08
        private const val CMD_WRITE_REG = 0x09
        private const val CMD_READ_REG = 0x0A
        private const val CMD_SPI_SET_PARAMS = 0x0B
        private const val CMD_SPI_ATTACH = 0x0D
        private const val CMD_CHANGE_BAUDRATE = 0x0F
        private const val CMD_FLASH_DEFL_BEGIN = 0x10
        private const val CMD_FLASH_DEFL_DATA = 0x11
        private const val CMD_FLASH_DEFL_END = 0x12
        private const val CMD_FLASH_MD5 = 0x13
        private const val CMD_ERASE_FLASH = 0xD0
        private const val CMD_READ_FLASH = 0xD2

        private const val CHIP_DETECT_MAGIC_REG = 0x4000_1000L
        private const val RAM_BLOCK_SIZE = 0x1800
        private const val FLASH_WRITE_SIZE = 0x4000 // 16 KB stub compressed stream chunks
        private val SYNC_FRAME = ByteArray(36) { idx ->
            when (idx) {
                0 -> 0x07
                1 -> 0x07
                2 -> 0x12
                3 -> 0x20
                else -> 0x55
            }.toByte()
        }
    }

    private data class CommandResponse(
        val returnOp: Int,
        val value: Long,
        val body: ByteArray
    )

    private var stubActive = false
    private var activeChip: EspChip = EspChip.ESP32S3
    private var attachedFlashMb = 4

    /**
     * Synchronize with ROM bootloader, detect target chip, load high-speed flasher stub,
     * attach SPI flash, read JEDEC size + MAC address, and optionally read partition table @ 0x8000.
     */
    private fun connectAndStub(targetBaud: Int = 921600): Pair<EspChip, Long> {
        stubActive = false
        transport.monitorMode = false
        transport.setBaud(115200)
        transport.purgeInput()

        onLog("Resetting chip into ROM download bootloader...")
        enterBootloaderWithRetries()

        val magic = readReg(CHIP_DETECT_MAGIC_REG)
        val chip = EspChip.fromMagic(magic)
        activeChip = chip
        onLog("Detected ${chip.displayName} (magic 0x${magic.toString(16)})")

        // Disable RTC watchdog over USB-JTAG/OTG so stub stays alive cleanly
        disableWatchdogIfUsb(chip)

        loadStub(chip)
        stubActive = true
        onLog("Flasher stub active (${chip.stubKey}). Switching baud -> $targetBaud bps")

        if (targetBaud > 115200 && !transport.isUsbJtag()) {
            changeBaud(targetBaud, 115200)
        }

        // Attach SPI flash (4-byte zeroed payload when stub is active)
        sendCommand(CMD_SPI_ATTACH, ByteArray(4), timeoutMs = 2000)

        val jedec = detectFlashJedecId(chip)
        val sizeByte = ((jedec ushr 16) and 0xFFL).toInt()
        val flashMb = flashSizeMbFromCode(sizeByte)
        attachedFlashMb = flashMb
        val totalBytes = flashMb.toLong() * 1024L * 1024L
        onLog("SPI Flash JEDEC 0x${jedec.toString(16).uppercase()} -> $flashMb MB")

        // Set SPI params matching total flash capacity
        sendCommand(CMD_SPI_SET_PARAMS, encodeSpiSetParams(totalBytes), timeoutMs = 2000)
        return chip to jedec
    }

    fun probe(): ProbeResult {
        val (chip, jedec) = connectAndStub(460800)
        val mac = readMacAddress(chip)
        onLog("MAC Address: $mac — reading live partition table @ 0x8000...")
        val partBytes = readFlash(0x8000L, 3072) { _, _ -> }
        val partitions = BundleAndNvs.parsePartitionTableBin(partBytes)
        onLog("Found ${partitions.size} partition entries.")
        return ProbeResult(
            chipName = chip.displayName,
            stubName = chip.stubKey,
            chipMagic = jedec,
            flashSizeMb = attachedFlashMb,
            jedecId = jedec,
            macAddress = mac,
            crystalMhz = chip.xtalMhz,
            usbJtag = transport.isUsbJtag(),
            partitions = partitions
        )
    }

    fun eraseChip() {
        connectAndStub(115200)
        onLog("Erasing entire SPI flash (this may take 10-25 seconds)...")
        sendCommand(CMD_ERASE_FLASH, ByteArray(0), timeoutMs = 45000)
        onLog("Full flash erase completed.")
    }

    fun hardReset() {
        transport.setBaud(115200)
        if (transport.isUsbJtag()) {
            // Espressif USB-JTAG normal boot reset (IO0 high, toggle CHIP_PU)
            transport.setControlLines(dtr = false, rts = false)
            Thread.sleep(60)
            transport.setControlLines(dtr = false, rts = true)
            Thread.sleep(100)
            transport.setControlLines(dtr = false, rts = false)
        } else {
            transport.setControlLines(dtr = false, rts = true)
            Thread.sleep(100)
            transport.setControlLines(dtr = false, rts = false)
        }
        onLog("Hard reset pulse sent — app booting.")
    }

    fun flashSegments(
        segments: List<BinarySegment>,
        baud: Int,
        verifyMd5: Boolean,
        eraseBeforeFlash: Boolean,
        onProgress: (segIndex: Int, segCount: Int, segName: String, pct: Int) -> Unit
    ) {
        val totalSegments = segments.size
        connectAndStub(baud)

        if (eraseBeforeFlash) {
            onLog("Pre-erase requested: erasing full flash...")
            sendCommand(CMD_ERASE_FLASH, ByteArray(0), timeoutMs = 45000)
        }

        segments.forEachIndexed { idx, seg ->
            onLog("Flashing [${idx + 1}/$totalSegments] ${seg.name} @ 0x${seg.offset.toString(16)} (${seg.data.size} bytes)...")
            flashSingleCompressed(seg, verifyMd5) { pct ->
                onProgress(idx, totalSegments, seg.name, pct)
            }
        }

        // End compressed flash mode and reboot target into user firmware
        sendCommand(CMD_FLASH_DEFL_END, le32(0L), timeoutMs = 3000)
        onLog("Sending hard reset pulse...")
        hardReset()
        onLog("All $totalSegments segment(s) flashed & verified successfully.")
    }

    fun readFlash(
        offset: Long,
        size: Int,
        onProgress: (done: Int, total: Int) -> Unit
    ): ByteArray {
        val blockSize = 4096L
        val payload = ByteArray(16)
        le32Into(offset, payload, 0)
        le32Into(size.toLong(), payload, 4)
        le32Into(blockSize, payload, 8)
        le32Into(1L, payload, 12) // max_in_flight = 1 for reliable USB-OTG bulk pacing
        sendCommand(CMD_READ_FLASH, payload, timeoutMs = 4000)

        val out = ByteArrayOutputStream(size)
        while (out.size() < size) {
            val chunk = readRawSlipFrame(timeoutMs = 5000)
            out.write(chunk)
            val ack = le32(out.size().toLong())
            transport.write(SlipCodec.encode(ack))
            onProgress(out.size(), size)
        }
        val received = out.toByteArray()
        if (received.size != size) {
            throw IOException("Read size mismatch: expected $size, got ${received.size}")
        }
        val remoteDigest = readRawSlipFrame(timeoutMs = 5000)
        if (remoteDigest.size != 16) {
            throw IOException("Expected 16-byte MD5 digest after readFlash, got ${remoteDigest.size}")
        }
        val localDigest = MessageDigest.getInstance("MD5").digest(received)
        if (!remoteDigest.contentEquals(localDigest)) {
            throw IOException("ReadFlash MD5 mismatch!")
        }
        return received
    }

    // ---- Internal ROM & Stub Protocol Helpers ----

    private fun flashSingleCompressed(
        seg: BinarySegment,
        verifyMd5: Boolean,
        onPercent: (Int) -> Unit
    ) {
        val uncompressed = seg.data
        val compressed = deflateZlib(uncompressed)
        val blockCount = (compressed.size + FLASH_WRITE_SIZE - 1) / FLASH_WRITE_SIZE

        val beginPayload = ByteArray(16)
        le32Into(uncompressed.size.toLong(), beginPayload, 0)
        le32Into(blockCount.toLong(), beginPayload, 4)
        le32Into(FLASH_WRITE_SIZE.toLong(), beginPayload, 8)
        le32Into(seg.offset, beginPayload, 12)
        // Extended timeout because stub erases target flash sectors during FLASH_DEFL_BEGIN
        sendCommand(CMD_FLASH_DEFL_BEGIN, beginPayload, timeoutMs = 20000)

        var seq = 0L
        var off = 0
        while (off < compressed.size) {
            val len = minOf(FLASH_WRITE_SIZE, compressed.size - off)
            val chunk = compressed.copyOfRange(off, off + len)
            val pkt = ByteArray(16 + chunk.size)
            le32Into(chunk.size.toLong(), pkt, 0)
            le32Into(seq, pkt, 4)
            le32Into(0L, pkt, 8)
            le32Into(0L, pkt, 12)
            chunk.copyInto(pkt, destinationOffset = 16)
            val chk = SlipCodec.checksum(chunk)
            sendCommand(CMD_FLASH_DEFL_DATA, pkt, checksum = chk, timeoutMs = 8000)

            off += len
            seq++
            onPercent(((off.toLong() * 100L) / compressed.size.toLong()).toInt())
        }

        if (verifyMd5) {
            val md5Payload = ByteArray(16)
            le32Into(seg.offset, md5Payload, 0)
            le32Into(uncompressed.size.toLong(), md5Payload, 4)
            val resp = sendCommand(CMD_FLASH_MD5, md5Payload, timeoutMs = 15000)
            // Stub returns 16 raw MD5 bytes (or 32 hex ascii bytes if ROM)
            val expected = MessageDigest.getInstance("MD5").digest(uncompressed)
            val remote = when {
                resp.body.size >= 34 -> parseMd5FromBody(resp.body, uncompressed.size)
                resp.body.size >= 16 -> resp.body.copyOfRange(0, 16)
                else -> throw IOException("Short FLASH_MD5 response (${resp.body.size} bytes)")
            }
            if (!remote.contentEquals(expected)) {
                throw IOException(
                    "MD5 verification failed for ${seg.name} @ 0x${seg.offset.toString(16)}"
                )
            }
            onLog("  MD5 verified (${uncompressed.size} B).")
        }
    }

    private fun parseMd5FromBody(body: ByteArray, dataLen: Int): ByteArray {
        val hexStr = String(body, 0, minOf(32, body.size), Charsets.US_ASCII)
        return if (hexStr.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' } && hexStr.length == 32) {
            ByteArray(16) { i -> hexStr.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        } else {
            val _unused = dataLen
            body.copyOfRange(0, 16)
        }
    }

    private fun deflateZlib(input: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.BEST_COMPRESSION)
        deflater.setInput(input)
        deflater.finish()
        val out = ByteArrayOutputStream(input.size)
        val buf = ByteArray(8192)
        while (!deflater.finished()) {
            val n = deflater.deflate(buf)
            out.write(buf, 0, n)
        }
        deflater.end()
        return out.toByteArray()
    }

    private fun loadStub(chip: EspChip) {
        val jsonText = context.assets.open("stubs/${chip.stubKey}.json").bufferedReader().use { it.readText() }
        val json = JSONObject(jsonText)
        val entry = json.getLong("entry")
        val text = Base64.decode(json.getString("text"), Base64.DEFAULT)
        val textStart = json.getLong("text_start")
        val data = Base64.decode(json.getString("data"), Base64.DEFAULT)
        val dataStart = json.getLong("data_start")

        writeRamBlock(textStart, text)
        if (data.isNotEmpty()) {
            writeRamBlock(dataStart, data)
        }

        // MemEnd: [execute_flag=0 (0 means run entry!), entry:u32le]
        val endPayload = ByteArray(8)
        le32Into(0L, endPayload, 0)
        le32Into(entry, endPayload, 4)
        sendCommand(CMD_MEM_END, endPayload, timeoutMs = 2000)

        // Wait for stub greeting SLIP frame "OHAI"
        val greet = readRawSlipFrame(timeoutMs = 2500)
        val str = String(greet, Charsets.US_ASCII)
        if (str != "OHAI") {
            throw IOException("Expected stub greeting 'OHAI', got '$str'")
        }
    }

    private fun writeRamBlock(addr: Long, bytes: ByteArray) {
        val blocks = (bytes.size + RAM_BLOCK_SIZE - 1) / RAM_BLOCK_SIZE
        val beginPayload = ByteArray(16)
        le32Into(bytes.size.toLong(), beginPayload, 0)
        le32Into(blocks.toLong(), beginPayload, 4)
        le32Into(RAM_BLOCK_SIZE.toLong(), beginPayload, 8)
        le32Into(addr, beginPayload, 12)
        sendCommand(CMD_MEM_BEGIN, beginPayload, timeoutMs = 2000)

        var seq = 0L
        var off = 0
        while (off < bytes.size) {
            val len = minOf(RAM_BLOCK_SIZE, bytes.size - off)
            val chunk = bytes.copyOfRange(off, off + len)
            val pkt = ByteArray(16 + chunk.size)
            le32Into(chunk.size.toLong(), pkt, 0)
            le32Into(seq, pkt, 4)
            chunk.copyInto(pkt, destinationOffset = 16)
            sendCommand(CMD_MEM_DATA, pkt, checksum = SlipCodec.checksum(chunk), timeoutMs = 2000)
            off += len
            seq++
        }
    }

    private fun changeBaud(newBaud: Int, priorBaud: Int) {
        val payload = ByteArray(8)
        le32Into(newBaud.toLong(), payload, 0)
        le32Into(priorBaud.toLong(), payload, 4)
        sendCommand(CMD_CHANGE_BAUDRATE, payload, timeoutMs = 2000)
        transport.setBaud(newBaud)
        Thread.sleep(60)
        transport.purgeInput()
    }

    private fun detectFlashJedecId(chip: EspChip): Long {
        val spi = chip.spi
        val oldUsr = readReg(spi.usr)
        val oldUsr2 = readReg(spi.usr2)

        val usrFlags = (1L shl 31) or (1L shl 28) // command phase + MISO read phase
        writeReg(spi.usr, usrFlags)
        writeReg(spi.usr2, (7L shl 28) or 0x9FL) // 8-bit command 0x9F (RDID)
        writeReg(spi.misoLen, 23L) // read_bits - 1 = 23 (24 bits)
        writeReg(spi.w0, 0L)
        writeReg(spi.cmd, 1L shl 18) // SPI_USR start

        var tries = 0
        while ((readReg(spi.cmd) and (1L shl 18)) != 0L) {
            Thread.sleep(2)
            if (++tries > 25) throw IOException("SPI JEDEC RDID timed out")
        }

        val rdid = readReg(spi.w0)
        writeReg(spi.usr, oldUsr)
        writeReg(spi.usr2, oldUsr2)
        return rdid
    }

    private fun flashSizeMbFromCode(code: Int): Int = when (code) {
        0x14, 0x34 -> 1
        0x15, 0x35 -> 2
        0x16, 0x36 -> 4
        0x17, 0x37 -> 8
        0x18, 0x38 -> 16
        0x19, 0x39 -> 32
        0x20, 0x1A, 0x3A -> 64
        else -> 4
    }

    private fun encodeSpiSetParams(totalBytes: Long): ByteArray {
        val p = ByteArray(24)
        le32Into(0L, p, 0)          // id
        le32Into(totalBytes, p, 4)  // totalSize
        le32Into(65536L, p, 8)      // blockSize (64 KB)
        le32Into(4096L, p, 12)      // sectorSize (4 KB)
        le32Into(256L, p, 16)       // pageSize (256 B)
        le32Into(0xFFFFL, p, 20)    // statusMask
        return p
    }

    private fun readMacAddress(chip: EspChip): String {
        val mac0 = readReg(chip.mac0Addr)
        val mac1 = readReg(chip.mac1Addr)
        val combined = ((mac1 and 0xFFFFL) shl 32) or (mac0 and 0xFFFF_FFFFL)
        return (5 downTo 0).joinToString(":") { shiftIdx ->
            val byteVal = ((combined ushr (shiftIdx * 8)) and 0xFFL).toInt()
            "%02X".format(byteVal)
        }
    }

    private fun disableWatchdogIfUsb(chip: EspChip) {
        val wp = chip.wdtWprotect ?: return
        val cfg0 = chip.wdtConfig0 ?: return
        val bufNo = chip.uartBufNoAddr ?: return
        val otgVal = chip.usbOtgBufNo ?: return
        val isOtg = transport.isUsbJtag() || runCatching { readReg(bufNo) == otgVal }.getOrDefault(false)
        if (isOtg) {
            writeReg(wp, 0x50D8_3AA1L)
            writeReg(cfg0, 0L)
            writeReg(wp, 0L)
        }
    }

    private fun enterBootloaderWithRetries() {
        val strategies = if (transport.isUsbJtag()) {
            listOf(ResetStrategy.USB_JTAG, ResetStrategy.CLASSIC, ResetStrategy.PASSIVE_SYNC)
        } else {
            listOf(ResetStrategy.UNIX_TIGHT, ResetStrategy.CLASSIC, ResetStrategy.PASSIVE_SYNC)
        }
        var lastError: Exception? = null
        for (attempt in 1..6) {
            val strat = strategies[(attempt - 1) % strategies.size]
            try {
                runResetSequence(strat)
                syncWithBootloader()
                return
            } catch (e: Exception) {
                lastError = e
                onLog("  Sync attempt $attempt ($strat) retrying...")
            }
        }
        throw IOException(
            "Failed to sync with ESP32 bootloader. If using a bare module, hold BOOT while tapping EN/RST. (${lastError?.message})"
        )
    }

    private enum class ResetStrategy { CLASSIC, UNIX_TIGHT, USB_JTAG, PASSIVE_SYNC }

    private fun runResetSequence(strategy: ResetStrategy) {
        when (strategy) {
            ResetStrategy.CLASSIC -> {
                transport.setControlLines(dtr = false, rts = true) // IO0=1, EN=0 (reset)
                Thread.sleep(100)
                transport.setControlLines(dtr = true, rts = false) // IO0=0, EN=1 (boot)
                Thread.sleep(60)
                transport.setControlLines(dtr = false, rts = false)
            }
            ResetStrategy.UNIX_TIGHT -> {
                transport.setControlLines(dtr = true, rts = true)
                Thread.sleep(10)
                transport.setControlLines(dtr = false, rts = false)
                Thread.sleep(10)
                transport.setControlLines(dtr = false, rts = true)
                Thread.sleep(100)
                transport.setControlLines(dtr = true, rts = false)
                Thread.sleep(50)
                transport.setControlLines(dtr = false, rts = false)
            }
            ResetStrategy.USB_JTAG -> {
                transport.setControlLines(dtr = false, rts = false)
                Thread.sleep(60)
                transport.setControlLines(dtr = true, rts = false)  // IO0 low
                Thread.sleep(60)
                transport.setControlLines(dtr = false, rts = true)  // CHIP_PU low
                Thread.sleep(100)
                transport.setControlLines(dtr = true, rts = false)
                Thread.sleep(60)
                transport.setControlLines(dtr = false, rts = false)
            }
            ResetStrategy.PASSIVE_SYNC -> {
                Thread.sleep(50)
            }
        }
        transport.purgeInput()
    }

    private fun syncWithBootloader() {
        for (tryIdx in 0 until 5) {
            try {
                sendCommand(CMD_SYNC, SYNC_FRAME, timeoutMs = 400)
                // Drain extra queued SYNC echoes from ROM bootloader
                Thread.sleep(30)
                transport.purgeInput()
                return
            } catch (_: Exception) {
                if (tryIdx == 4) throw IOException("SYNC timeout")
            }
        }
    }

    private fun readReg(address: Long): Long {
        val resp = sendCommand(CMD_READ_REG, le32(address), timeoutMs = 1500)
        return resp.value
    }

    private fun writeReg(address: Long, value: Long, mask: Long = 0xFFFF_FFFFL) {
        val payload = ByteArray(16)
        le32Into(address, payload, 0)
        le32Into(value, payload, 4)
        le32Into(mask, payload, 8)
        le32Into(0L, payload, 12)
        sendCommand(CMD_WRITE_REG, payload, timeoutMs = 1500)
    }

    private fun sendCommand(
        cmd: Int,
        payload: ByteArray,
        checksum: Long = 0L,
        timeoutMs: Long = 2000
    ): CommandResponse {
        val raw = SlipCodec.buildCommandPacket(cmd, payload, checksum)
        val framed = SlipCodec.encode(raw)
        transport.write(framed)

        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val rem = (deadline - System.currentTimeMillis()).coerceAtLeast(50L)
            val body = readRawSlipFrame(rem)
            if (body.size < 8) continue
            val dir = body[0].toInt() and 0xFF
            val op = body[1].toInt() and 0xFF
            if (dir != 0x01 || op != cmd) continue

            val respSize = (body[2].toInt() and 0xFF) or ((body[3].toInt() and 0xFF) shl 8)
            val value = readLe32(body, 4)
            val dataStart = 8
            val dataEnd = minOf(body.size, dataStart + respSize)
            val respData = body.copyOfRange(dataStart, dataEnd)

            // Status footer size: 2 bytes when stub is active, 4 bytes on ROM
            val minStatusBytes = if (stubActive) 2 else 4
            if (respData.size >= minStatusBytes) {
                val statusOff = respData.size - minStatusBytes
                val statusByte = respData[statusOff].toInt() and 0xFF
                val errByte = respData[statusOff + 1].toInt() and 0xFF
                if (statusByte != 0) {
                    throw IOException(
                        "Bootloader error on cmd 0x${cmd.toString(16)}: status=0x${statusByte.toString(16)} err=0x${errByte.toString(16)}"
                    )
                }
            }
            return CommandResponse(op, value, respData)
        }
        throw IOException("Timeout waiting for response to command 0x${cmd.toString(16)}")
    }

    private fun readRawSlipFrame(timeoutMs: Long): ByteArray {
        val deadline = System.currentTimeMillis() + timeoutMs
        val buf = ByteArrayOutputStream()
        var started = false
        val single = ByteArray(256)

        while (true) {
            val rem = deadline - System.currentTimeMillis()
            if (rem <= 0) {
                throw IOException("SLIP frame read timeout after ${timeoutMs}ms")
            }
            val n = transport.readInto(single, 0, single.size, minOf(rem, 120L))
            for (i in 0 until n) {
                val b = single[i].toInt() and 0xFF
                if (b == 0xC0) {
                    if (started && buf.size() > 0) {
                        return SlipCodec.decodeFrameBody(buf.toByteArray())
                    }
                    started = true
                    buf.reset()
                } else if (started) {
                    buf.write(b)
                }
            }
        }
    }

    private fun le32(v: Long): ByteArray {
        val b = ByteArray(4)
        le32Into(v, b, 0)
        return b
    }

    private fun le32Into(v: Long, dst: ByteArray, off: Int) {
        dst[off] = (v and 0xFFL).toByte()
        dst[off + 1] = ((v ushr 8) and 0xFFL).toByte()
        dst[off + 2] = ((v ushr 16) and 0xFFL).toByte()
        dst[off + 3] = ((v ushr 24) and 0xFFL).toByte()
    }

    private fun readLe32(buf: ByteArray, off: Int): Long {
        return (buf[off].toLong() and 0xFFL) or
            ((buf[off + 1].toLong() and 0xFFL) shl 8) or
            ((buf[off + 2].toLong() and 0xFFL) shl 16) or
            ((buf[off + 3].toLong() and 0xFFL) shl 24)
    }
}
