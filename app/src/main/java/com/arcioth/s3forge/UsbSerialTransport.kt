package com.arcioth.s3forge

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import androidx.core.content.ContextCompat
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

/**
 * Pure-Kotlin Android USB Host OTG serial transport supporting QinHeng CDC-ACM (1A86:55D3),
 * Espressif USB-JTAG/Serial (303A:1001), CH340/CH341, CP210x, and FTDI adapters.
 */
class UsbSerialTransport(private val context: Context) {

    enum class DriverType(val label: String) {
        CDC_ACM("CDC-ACM"),
        CH340("CH340/CH341"),
        CP210X("CP210x"),
        FTDI("FTDI")
    }

    data class UsbPortInfo(
        val deviceId: Int,
        val deviceName: String,
        val vendorId: Int,
        val productId: Int,
        val chipDriver: DriverType,
        val productName: String,
        val serialNumber: String,
        val hasPermission: Boolean,
        val isUsbJtag: Boolean
    )

    private val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
    private var activeDevice: UsbDevice? = null
    private var activeInfo: UsbPortInfo? = null
    private var connection: UsbDeviceConnection? = null
    private val claimedInterfaces = mutableListOf<UsbInterface>()
    private var controlInterfaceIndex = 0
    private var endpointIn: UsbEndpoint? = null
    private var endpointOut: UsbEndpoint? = null
    private var driverType = DriverType.CDC_ACM
    private var currentBaud = 115200
    private var currentDtr = false
    private var currentRts = false

    private val readerRunning = AtomicBoolean(false)
    private var readerThread: Thread? = null
    private val rxLock = Object()
    private var rxBuffer = ByteArray(256 * 1024)
    private var rxHead = 0
    private var rxTail = 0
    private var rxCount = 0

    @Volatile
    var monitorMode = false

    @Volatile
    var onMonitorBytes: ((ByteArray) -> Unit)? = null

    fun listPorts(): List<UsbPortInfo> {
        val result = mutableListOf<UsbPortInfo>()
        for (dev in usbManager.deviceList.values) {
            val driver = detectDriver(dev) ?: continue
            val isJtag = dev.vendorId == 0x303A && (dev.productId == 0x1001 || dev.productId == 0x1002)
            val safeProduct = runCatching { dev.productName }.getOrNull() ?: "USB Serial"
            val safeSerial = if (usbManager.hasPermission(dev)) {
                runCatching { dev.serialNumber }.getOrNull().orEmpty()
            } else {
                ""
            }
            result.add(
                UsbPortInfo(
                    deviceId = dev.deviceId,
                    deviceName = dev.deviceName,
                    vendorId = dev.vendorId,
                    productId = dev.productId,
                    chipDriver = driver,
                    productName = safeProduct,
                    serialNumber = safeSerial,
                    hasPermission = usbManager.hasPermission(dev),
                    isUsbJtag = isJtag
                )
            )
        }
        return result.sortedBy { it.deviceId }
    }

    fun isConnected(): Boolean = connection != null && endpointIn != null && endpointOut != null

    fun connectedInfo(): UsbPortInfo? = if (isConnected()) activeInfo else null

    fun isUsbJtag(): Boolean = activeInfo?.isUsbJtag == true

    /**
     * Ensures USB permission (using FLAG_MUTABLE required by Android 12 / HarmonyOS 3)
     * and opens the selected device at 115200 bps.
     */
    fun open(deviceId: Int? = null, initialBaud: Int = 115200): UsbPortInfo {
        val ports = listPorts()
        if (ports.isEmpty()) {
            throw IOException("No compatible USB-UART / ESP32-S3 OTG device detected. Check OTG cable & power.")
        }
        val targetInfo = if (deviceId != null) {
            ports.firstOrNull { it.deviceId == deviceId }
                ?: throw IOException("Selected USB device ($deviceId) is no longer attached.")
        } else {
            ports.first()
        }
        val dev = usbManager.deviceList.values.firstOrNull { it.deviceId == targetInfo.deviceId }
            ?: throw IOException("USB device disappeared before opening.")

        if (!usbManager.hasPermission(dev)) {
            val granted = requestPermissionBlocking(dev)
            if (!granted) {
                throw IOException("USB permission denied by user for ${targetInfo.productName}.")
            }
        }

        close()

        val conn = usbManager.openDevice(dev)
            ?: throw IOException("Failed to open USB device connection (${targetInfo.deviceName}).")

        val resolved = resolveInterfaces(dev, conn, targetInfo.chipDriver)
        connection = conn
        activeDevice = dev
        driverType = targetInfo.chipDriver
        controlInterfaceIndex = resolved.controlInterfaceId
        endpointIn = resolved.epIn
        endpointOut = resolved.epOut
        currentBaud = initialBaud

        activeInfo = targetInfo.copy(
            hasPermission = true,
            serialNumber = runCatching { dev.serialNumber }.getOrNull().orEmpty()
        )

        initChip(conn, targetInfo.chipDriver, initialBaud)
        purgeInput()
        startReaderThread()
        return activeInfo!!
    }

    fun close() {
        stopReaderThread()
        val conn = connection
        connection = null
        activeDevice = null
        activeInfo = null
        endpointIn = null
        endpointOut = null
        if (conn != null) {
            for (iface in claimedInterfaces) {
                runCatching { conn.releaseInterface(iface) }
            }
            claimedInterfaces.clear()
            runCatching { conn.close() }
        } else {
            claimedInterfaces.clear()
        }
        purgeInput()
    }

    fun setBaud(baud: Int) {
        val conn = connection ?: throw IOException("USB serial port is not open.")
        currentBaud = baud
        when (driverType) {
            DriverType.CDC_ACM -> cdcSetLineCoding(conn, baud)
            DriverType.CH340 -> ch340SetBaud(conn, baud)
            DriverType.CP210X -> cp210xSetBaud(conn, baud)
            DriverType.FTDI -> ftdiSetBaud(conn, baud)
        }
    }

    fun setControlLines(dtr: Boolean, rts: Boolean) {
        val conn = connection ?: throw IOException("USB serial port is not open.")
        currentDtr = dtr
        currentRts = rts
        when (driverType) {
            DriverType.CDC_ACM -> cdcSetControlLineState(conn, dtr, rts)
            DriverType.CH340 -> ch340SetHandshake(conn, dtr, rts)
            DriverType.CP210X -> cp210xSetMhs(conn, dtr, rts)
            DriverType.FTDI -> ftdiSetModemCtrl(conn, dtr, rts)
        }
    }

    fun write(data: ByteArray, timeoutMs: Int = 3000) {
        val conn = connection ?: throw IOException("USB port closed.")
        val epOut = endpointOut ?: throw IOException("USB OUT endpoint missing.")
        val maxPacket = maxOf(epOut.maxPacketSize, 64)
        var offset = 0
        while (offset < data.size) {
            val len = min(data.size - offset, 4096)
            val chunk = data.copyOfRange(offset, offset + len)
            val sent = conn.bulkTransfer(epOut, chunk, len, timeoutMs)
            if (sent <= 0) {
                throw IOException("USB bulkTransfer write failed ($sent) at offset $offset/${data.size}")
            }
            offset += sent
            // Avoid zero-length packet stalls only if exact USB packet boundary wasn't needed
            if (sent < len && maxPacket > 0) {
                Thread.sleep(1)
            }
        }
    }

    fun purgeInput() {
        synchronized(rxLock) {
            rxHead = 0
            rxTail = 0
            rxCount = 0
        }
    }

    fun readBytes(maxLen: Int, timeoutMs: Long): ByteArray {
        val out = ByteArray(maxLen)
        val n = readInto(out, 0, maxLen, timeoutMs)
        return if (n == out.size) out else out.copyOf(n)
    }

    fun readInto(dest: ByteArray, destOffset: Int, maxLen: Int, timeoutMs: Long): Int {
        val deadline = System.currentTimeMillis() + timeoutMs
        synchronized(rxLock) {
            while (rxCount == 0) {
                val rem = deadline - System.currentTimeMillis()
                if (rem <= 0) return 0
                if (!readerRunning.get()) return 0
                rxLock.wait(rem)
            }
            val toRead = min(maxLen, rxCount)
            for (i in 0 until toRead) {
                dest[destOffset + i] = rxBuffer[rxHead]
                rxHead = (rxHead + 1) % rxBuffer.size
            }
            rxCount -= toRead
            return toRead
        }
    }

    private fun pushRxBytes(data: ByteArray, length: Int) {
        if (length <= 0) return
        if (monitorMode) {
            onMonitorBytes?.invoke(data.copyOf(length))
            return
        }
        synchronized(rxLock) {
            for (i in 0 until length) {
                if (rxCount == rxBuffer.size) {
                    // Drop oldest byte if overrun
                    rxHead = (rxHead + 1) % rxBuffer.size
                    rxCount--
                }
                rxBuffer[rxTail] = data[i]
                rxTail = (rxTail + 1) % rxBuffer.size
                rxCount++
            }
            rxLock.notifyAll()
        }
    }

    private fun startReaderThread() {
        stopReaderThread()
        val epIn = endpointIn ?: return
        val conn = connection ?: return
        readerRunning.set(true)
        val t = Thread({
            val buf = ByteArray(maxOf(epIn.maxPacketSize * 4, 2048))
            while (readerRunning.get()) {
                val n = conn.bulkTransfer(epIn, buf, buf.size, 80)
                if (n > 0) {
                    if (driverType == DriverType.FTDI) {
                        // FTDI prefixes every bulk IN USB packet with 2 modem status bytes
                        if (n > 2) {
                            pushRxBytes(buf.copyOfRange(2, n), n - 2)
                        }
                    } else {
                        pushRxBytes(buf, n)
                    }
                } else if (n < 0 && connection == null) {
                    break
                }
            }
        }, "s3forge-usb-rx")
        t.isDaemon = true
        readerThread = t
        t.start()
    }

    private fun stopReaderThread() {
        readerRunning.set(false)
        synchronized(rxLock) { rxLock.notifyAll() }
        readerThread?.let {
            if (it !== Thread.currentThread()) {
                runCatching { it.join(300) }
            }
        }
        readerThread = null
    }

    private fun requestPermissionBlocking(dev: UsbDevice): Boolean {
        val action = "${context.packageName}.USB_PERMISSION"
        val latch = CountDownLatch(1)
        var granted = false
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action == action) {
                    val receivedDev = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                    }
                    if (receivedDev == null || receivedDev.deviceId == dev.deviceId) {
                        granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                        latch.countDown()
                    }
                }
            }
        }
        val filter = IntentFilter(action)
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
        return try {
            val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE
            } else {
                0
            }
            val intent = Intent(action).setPackage(context.packageName)
            val pi = PendingIntent.getBroadcast(context, dev.deviceId, intent, piFlags)
            usbManager.requestPermission(dev, pi)
            latch.await(25, TimeUnit.SECONDS)
            granted || usbManager.hasPermission(dev)
        } finally {
            runCatching { context.unregisterReceiver(receiver) }
        }
    }

    private data class EndpointPair(
        val controlInterfaceId: Int,
        val epIn: UsbEndpoint,
        val epOut: UsbEndpoint
    )

    private fun resolveInterfaces(
        dev: UsbDevice,
        conn: UsbDeviceConnection,
        driver: DriverType
    ): EndpointPair {
        var controlId = 0
        var epIn: UsbEndpoint? = null
        var epOut: UsbEndpoint? = null

        for (i in 0 until dev.interfaceCount) {
            val iface = dev.getInterface(i)
            val isComm = iface.interfaceClass == UsbConstants.USB_CLASS_COMM
            val isData = iface.interfaceClass == UsbConstants.USB_CLASS_CDC_DATA
            val isVendor = iface.interfaceClass == UsbConstants.USB_CLASS_VENDOR_SPEC

            if (driver == DriverType.CDC_ACM) {
                if (isComm || isData) {
                    if (!conn.claimInterface(iface, true)) {
                        throw IOException("Failed to claim USB CDC interface $i.")
                    }
                    claimedInterfaces.add(iface)
                    if (isComm) controlId = iface.id
                }
            } else if (i == 0 || isVendor) {
                if (conn.claimInterface(iface, true)) {
                    claimedInterfaces.add(iface)
                    if (i == 0) controlId = iface.id
                }
            }

            if (epIn == null || epOut == null) {
                var candIn: UsbEndpoint? = null
                var candOut: UsbEndpoint? = null
                for (e in 0 until iface.endpointCount) {
                    val ep = iface.getEndpoint(e)
                    if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                        if (ep.direction == UsbConstants.USB_DIR_IN) candIn = ep
                        else if (ep.direction == UsbConstants.USB_DIR_OUT) candOut = ep
                    }
                }
                if (candIn != null && candOut != null) {
                    if (!claimedInterfaces.contains(iface)) {
                        if (!conn.claimInterface(iface, true)) {
                            throw IOException("Failed to claim USB data interface $i.")
                        }
                        claimedInterfaces.add(iface)
                    }
                    epIn = candIn
                    epOut = candOut
                }
            }
        }

        if (epIn == null || epOut == null) {
            throw IOException("USB bulk IN/OUT endpoints not found on ${dev.deviceName}.")
        }
        return EndpointPair(controlId, epIn, epOut)
    }

    private fun detectDriver(dev: UsbDevice): DriverType? {
        val vid = dev.vendorId
        val pid = dev.productId
        when (vid) {
            0x1A86 -> {
                return when (pid) {
                    0x7523, 0x5523 -> DriverType.CH340
                    0x55D3, 0x55D4, 0x55D5, 0x55DC -> DriverType.CDC_ACM
                    else -> DriverType.CDC_ACM
                }
            }
            0x303A -> return DriverType.CDC_ACM
            0x10C4 -> return DriverType.CP210X
            0x0403 -> return DriverType.FTDI
        }
        for (i in 0 until dev.interfaceCount) {
            if (dev.getInterface(i).interfaceClass == UsbConstants.USB_CLASS_COMM) {
                return DriverType.CDC_ACM
            }
        }
        return null
    }

    // ---- Chip-specific USB Control Transfers ----

    private fun initChip(conn: UsbDeviceConnection, driver: DriverType, baud: Int) {
        when (driver) {
            DriverType.CDC_ACM -> {
                cdcSetLineCoding(conn, baud)
                cdcSetControlLineState(conn, dtr = false, rts = false)
            }
            DriverType.CH340 -> {
                val dummy = ByteArray(2)
                conn.controlTransfer(0xC0, 0x5F, 0, 0, dummy, 2, 1000)
                conn.controlTransfer(0x40, 0xA1, 0, 0, null, 0, 1000)
                ch340SetBaud(conn, baud)
                conn.controlTransfer(0x40, 0x9A, 0x2518, 0x0050, null, 0, 1000)
                ch340SetHandshake(conn, dtr = false, rts = false)
                conn.controlTransfer(0x40, 0xA1, 0x501F, 0xD90A, null, 0, 1000)
                ch340SetBaud(conn, baud)
                ch340SetHandshake(conn, dtr = false, rts = false)
            }
            DriverType.CP210X -> {
                conn.controlTransfer(0x41, 0x00, 0x0001, controlInterfaceIndex, null, 0, 1000)
                cp210xSetBaud(conn, baud)
                cp210xSetMhs(conn, dtr = false, rts = false)
            }
            DriverType.FTDI -> {
                conn.controlTransfer(0x40, 0x00, 0x0000, controlInterfaceIndex, null, 0, 1000)
                ftdiSetBaud(conn, baud)
                conn.controlTransfer(0x40, 0x04, 0x0008, controlInterfaceIndex, null, 0, 1000) // 8N1
                ftdiSetModemCtrl(conn, dtr = false, rts = false)
            }
        }
    }

    private fun cdcSetLineCoding(conn: UsbDeviceConnection, baud: Int) {
        val msg = byteArrayOf(
            (baud and 0xFF).toByte(),
            ((baud ushr 8) and 0xFF).toByte(),
            ((baud ushr 16) and 0xFF).toByte(),
            ((baud ushr 24) and 0xFF).toByte(),
            0x00, // 1 stop bit
            0x00, // no parity
            0x08  // 8 data bits
        )
        conn.controlTransfer(0x21, 0x20, 0, controlInterfaceIndex, msg, msg.size, 1000)
    }

    private fun cdcSetControlLineState(conn: UsbDeviceConnection, dtr: Boolean, rts: Boolean) {
        val valBits = (if (dtr) 0x01 else 0x00) or (if (rts) 0x02 else 0x00)
        conn.controlTransfer(0x21, 0x22, valBits, controlInterfaceIndex, null, 0, 1000)
    }

    private fun ch340SetBaud(conn: UsbDeviceConnection, baud: Int) {
        val factorOffset = when (baud) {
            921600 -> Pair(0xF3, 7)
            460800 -> Pair(0xE6, 7)
            230400 -> Pair(0xCC, 7)
            115200 -> Pair(0xCC, 3)
            57600 -> Pair(0x98, 3)
            38400 -> Pair(0x64, 3)
            19200 -> Pair(0xD9, 2)
            else -> {
                // Default divisor formula matching Linux ch341.c
                val base = 1532620800L / baud
                Pair(((0x10000 - base / 8) and 0xFF).toInt(), 3)
            }
        }
        val regValue = ((factorOffset.first and 0xFF) shl 8) or (factorOffset.second and 0xFF) or 0x80
        conn.controlTransfer(0x40, 0x9A, 0x1312, regValue, null, 0, 1000)
        conn.controlTransfer(0x40, 0x9A, 0x0F2C, 0x0007, null, 0, 1000)
    }

    private fun ch340SetHandshake(conn: UsbDeviceConnection, dtr: Boolean, rts: Boolean) {
        // Active-low DTR (bit 5) and RTS (bit 6)
        val bits = 0xFF xor (if (dtr) 0x20 else 0) xor (if (rts) 0x40 else 0)
        conn.controlTransfer(0x40, 0xA4, bits, 0, null, 0, 1000)
    }

    private fun cp210xSetBaud(conn: UsbDeviceConnection, baud: Int) {
        val data = byteArrayOf(
            (baud and 0xFF).toByte(),
            ((baud ushr 8) and 0xFF).toByte(),
            ((baud ushr 16) and 0xFF).toByte(),
            ((baud ushr 24) and 0xFF).toByte()
        )
        conn.controlTransfer(0x41, 0x1E, 0, controlInterfaceIndex, data, 4, 1000)
    }

    private fun cp210xSetMhs(conn: UsbDeviceConnection, dtr: Boolean, rts: Boolean) {
        val value = 0x0300 or (if (dtr) 0x0001 else 0) or (if (rts) 0x0002 else 0)
        conn.controlTransfer(0x41, 0x07, value, controlInterfaceIndex, null, 0, 1000)
    }

    private fun ftdiSetBaud(conn: UsbDeviceConnection, baud: Int) {
        val divisor = 3000000 / baud
        val index = 0
        conn.controlTransfer(0x40, 0x03, divisor and 0xFFFF, index, null, 0, 1000)
    }

    private fun ftdiSetModemCtrl(conn: UsbDeviceConnection, dtr: Boolean, rts: Boolean) {
        val value = 0x0300 or (if (dtr) 0x0001 else 0) or (if (rts) 0x0002 else 0)
        conn.controlTransfer(0x40, 0x01, value, controlInterfaceIndex, null, 0, 1000)
    }
}
