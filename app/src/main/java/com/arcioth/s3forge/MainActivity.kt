package com.arcioth.s3forge

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var transport: UsbSerialTransport
    private val worker = Executors.newSingleThreadExecutor()
    private val busy = AtomicBoolean(false)

    // In-memory store for custom SAF-picked segments or loaded ZIP contents
    private val pickedSegments = mutableListOf<BinarySegment>()
    private var pendingExportBytes: ByteArray? = null

    private val openFilesLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        if (uris.isEmpty()) return@registerForActivityResult
        worker.execute {
            try {
                for (uri in uris) {
                    val fileName = resolveFileName(uri)
                    val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: throw IllegalStateException("Cannot read $fileName")
                    if (fileName.endsWith(".zip", ignoreCase = true)) {
                        val extracted = BundleAndNvs.loadZipBundle(bytes)
                        synchronized(pickedSegments) {
                            pickedSegments.clear()
                            pickedSegments.addAll(extracted)
                        }
                        emitLog("Loaded ZIP bundle '$fileName' (${extracted.size} segment(s)).")
                    } else {
                        val guessedOffset = guessOffsetForFilename(fileName)
                        synchronized(pickedSegments) {
                            pickedSegments.add(
                                BinarySegment(name = fileName, offset = guessedOffset, data = bytes)
                            )
                        }
                        emitLog("Added '$fileName' (${bytes.size} B) @ 0x${guessedOffset.toString(16)}")
                    }
                }
                dispatchEvent("customChanged", JSONObject().toString())
            } catch (e: Exception) {
                emitLog("File load error: ${e.message}")
                dispatchEvent("error", JSONObject().put("message", e.message ?: "File error").toString())
            }
        }
    }

    private val saveDocLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri: Uri? ->
        val bytes = pendingExportBytes
        pendingExportBytes = null
        if (uri == null || bytes == null) return@registerForActivityResult
        worker.execute {
            try {
                contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                emitLog("Exported ${bytes.size} bytes cleanly.")
                dispatchEvent("toast", JSONObject().put("message", "Exported ${bytes.size} bytes").toString())
            } catch (e: Exception) {
                emitLog("Export error: ${e.message}")
            }
        }
    }

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            if (action == UsbManager.ACTION_USB_DEVICE_ATTACHED ||
                action == UsbManager.ACTION_USB_DEVICE_DETACHED
            ) {
                if (action == UsbManager.ACTION_USB_DEVICE_DETACHED && !transport.isConnected()) {
                    transport.close()
                }
                dispatchEvent("usbChanged", JSONObject().put("action", action).toString())
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        transport = UsbSerialTransport(this)
        transport.onMonitorBytes = { bytes ->
            val text = String(bytes, Charsets.UTF_8)
            dispatchEvent("serialRx", JSONObject().put("text", text).toString())
        }

        webView = WebView(this).apply {
            setBackgroundColor(0xFF090A0D.toInt())
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            webViewClient = WebViewClient()
            webChromeClient = WebChromeClient()
            addJavascriptInterface(ForgeBridge(), "S3Forge")
        }
        setContentView(webView)

        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(this, usbReceiver, filter, ContextCompat.RECEIVER_EXPORTED)

        webView.loadUrl("file:///android_asset/studio.html")
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(usbReceiver) }
        transport.close()
        worker.shutdownNow()
        super.onDestroy()
    }

    private fun resolveFileName(uri: Uri): String {
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && cursor.moveToFirst()) {
                return cursor.getString(idx) ?: "firmware.bin"
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "firmware.bin"
    }

    private fun guessOffsetForFilename(name: String): Long {
        val lower = name.lowercase()
        return when {
            "bootloader" in lower -> 0x0L
            "partition" in lower -> 0x8000L
            "boot_app0" in lower || "otadata" in lower -> 0xE000L
            "nvs" in lower -> 0x9000L
            "factory" in lower || "merged" in lower -> 0x0L
            else -> 0x10000L
        }
    }

    private fun emitLog(msg: String) {
        dispatchEvent("log", JSONObject().put("line", msg).toString())
    }

    private fun dispatchEvent(eventType: String, jsonPayload: String) {
        val js = "window.__forgeEvent && window.__forgeEvent(${JSONObject.quote(eventType)}, $jsonPayload);"
        runOnUiThread {
            if (::webView.isInitialized) {
                webView.evaluateJavascript(js, null)
            }
        }
    }

    private fun ensurePortOpen(deviceId: Int? = null, initialBaud: Int = 115200) {
        if (!transport.isConnected()) {
            val info = transport.open(deviceId, initialBaud)
            emitLog("Connected: ${info.productName} [${info.chipDriver.label}] VID:PID=%04X:%04X".format(info.vendorId, info.productId))
            dispatchEvent("usbChanged", JSONObject().put("connected", true).toString())
        }
    }

    inner class ForgeBridge {

        @JavascriptInterface
        fun listPortsJson(): String {
            val connected = transport.connectedInfo()
            val arr = JSONArray()
            for (p in transport.listPorts()) {
                arr.put(
                    JSONObject()
                        .put("deviceId", p.deviceId)
                        .put("deviceName", p.deviceName)
                        .put("vendorId", "%04X".format(p.vendorId))
                        .put("productId", "%04X".format(p.productId))
                        .put("driver", p.chipDriver.label)
                        .put("productName", p.productName)
                        .put("serialNumber", p.serialNumber)
                        .put("hasPermission", p.hasPermission)
                        .put("isUsbJtag", p.isUsbJtag)
                        .put("connected", connected?.deviceId == p.deviceId)
                )
            }
            return JSONObject()
                .put("connected", connected != null)
                .put("connectedDeviceId", connected?.deviceId ?: -1)
                .put("ports", arr)
                .toString()
        }

        @JavascriptInterface
        fun getVaultJson(): String {
            return assets.open("vault/catalog.json").bufferedReader().use { it.readText() }
        }

        @JavascriptInterface
        fun connectPort(deviceId: Int) {
            if (!busy.compareAndSet(false, true)) return
            worker.execute {
                try {
                    val info = transport.open(if (deviceId > 0) deviceId else null, 115200)
                    emitLog("OTG Opened: ${info.productName} (${info.chipDriver.label})")
                    dispatchEvent("usbChanged", JSONObject().put("connected", true).toString())
                } catch (e: Exception) {
                    emitLog("USB Connect failed: ${e.message}")
                    dispatchEvent("error", JSONObject().put("message", e.message ?: "Connect failed").toString())
                } finally {
                    busy.set(false)
                }
            }
        }

        @JavascriptInterface
        fun disconnectPort() {
            transport.close()
            emitLog("USB OTG disconnected.")
            dispatchEvent("usbChanged", JSONObject().put("connected", false).toString())
        }

        @JavascriptInterface
        fun probeChip(deviceId: Int) {
            if (!busy.compareAndSet(false, true)) {
                dispatchEvent("error", JSONObject().put("message", "Device busy with active task").toString())
                return
            }
            worker.execute {
                try {
                    ensurePortOpen(if (deviceId > 0) deviceId else null)
                    val flasher = EspFlasher(this@MainActivity, transport, ::emitLog)
                    val probe = flasher.probe()
                    val partsArr = JSONArray()
                    for (pt in probe.partitions) {
                        partsArr.put(
                            JSONObject()
                                .put("label", pt.label)
                                .put("ptype", pt.ptype)
                                .put("subtype", pt.subtype)
                                .put("offsetHex", pt.offsetHex)
                                .put("sizeHuman", pt.sizeHuman)
                                .put("size", pt.size)
                        )
                    }
                    val res = JSONObject()
                        .put("chipName", probe.chipName)
                        .put("flashSizeMb", probe.flashSizeMb)
                        .put("jedecHex", "0x" + probe.jedecId.toString(16).uppercase())
                        .put("macAddress", probe.macAddress)
                        .put("crystalMhz", probe.crystalMhz)
                        .put("usbJtag", probe.usbJtag)
                        .put("partitions", partsArr)
                    dispatchEvent("probeResult", res.toString())
                } catch (e: Exception) {
                    emitLog("Probe failed: ${e.message}")
                    dispatchEvent("error", JSONObject().put("message", e.message ?: "Probe failed").toString())
                } finally {
                    busy.set(false)
                }
            }
        }

        @JavascriptInterface
        fun flashVaultBundle(assetPath: String, deviceId: Int, baud: Int, verifyMd5: Boolean, eraseBefore: Boolean) {
            if (!busy.compareAndSet(false, true)) {
                dispatchEvent("error", JSONObject().put("message", "Flasher is busy").toString())
                return
            }
            worker.execute {
                try {
                    ensurePortOpen(if (deviceId > 0) deviceId else null)
                    emitLog("Unpacking built-in bundle: $assetPath...")
                    val zipBytes = assets.open(assetPath).use { it.readBytes() }
                    val segments = BundleAndNvs.loadZipBundle(zipBytes)
                    val flasher = EspFlasher(this@MainActivity, transport, ::emitLog)
                    flasher.flashSegments(segments, baud, verifyMd5, eraseBefore) { idx, total, name, pct ->
                        dispatchEvent(
                            "progress",
                            JSONObject()
                                .put("segIndex", idx + 1)
                                .put("segCount", total)
                                .put("segName", name)
                                .put("percent", pct)
                                .toString()
                        )
                    }
                    dispatchEvent("flashDone", JSONObject().put("ok", true).put("title", assetPath).toString())
                } catch (e: Exception) {
                    emitLog("Flash ERROR: ${e.message}")
                    dispatchEvent("error", JSONObject().put("message", e.message ?: "Flash failed").toString())
                } finally {
                    busy.set(false)
                }
            }
        }

        @JavascriptInterface
        fun flashPickedSegments(deviceId: Int, baud: Int, verifyMd5: Boolean, eraseBefore: Boolean) {
            val snapshot = synchronized(pickedSegments) { pickedSegments.toList() }
            if (snapshot.isEmpty()) {
                dispatchEvent("error", JSONObject().put("message", "Add .zip bundle or .bin segment(s) first").toString())
                return
            }
            if (!busy.compareAndSet(false, true)) {
                dispatchEvent("error", JSONObject().put("message", "Flasher is busy").toString())
                return
            }
            worker.execute {
                try {
                    ensurePortOpen(if (deviceId > 0) deviceId else null)
                    val flasher = EspFlasher(this@MainActivity, transport, ::emitLog)
                    flasher.flashSegments(snapshot, baud, verifyMd5, eraseBefore) { idx, total, name, pct ->
                        dispatchEvent(
                            "progress",
                            JSONObject()
                                .put("segIndex", idx + 1)
                                .put("segCount", total)
                                .put("segName", name)
                                .put("percent", pct)
                                .toString()
                        )
                    }
                    dispatchEvent("flashDone", JSONObject().put("ok", true).put("title", "Custom Queue").toString())
                } catch (e: Exception) {
                    emitLog("Custom Flash ERROR: ${e.message}")
                    dispatchEvent("error", JSONObject().put("message", e.message ?: "Custom flash failed").toString())
                } finally {
                    busy.set(false)
                }
            }
        }

        @JavascriptInterface
        fun eraseFlash(deviceId: Int) {
            if (!busy.compareAndSet(false, true)) return
            worker.execute {
                try {
                    ensurePortOpen(if (deviceId > 0) deviceId else null)
                    val flasher = EspFlasher(this@MainActivity, transport, ::emitLog)
                    flasher.eraseChip()
                    dispatchEvent("toast", JSONObject().put("message", "Full flash erased cleanly").toString())
                } catch (e: Exception) {
                    emitLog("Erase ERROR: ${e.message}")
                    dispatchEvent("error", JSONObject().put("message", e.message ?: "Erase failed").toString())
                } finally {
                    busy.set(false)
                }
            }
        }

        @JavascriptInterface
        fun hardResetChip(deviceId: Int) {
            if (!busy.compareAndSet(false, true)) return
            worker.execute {
                try {
                    ensurePortOpen(if (deviceId > 0) deviceId else null)
                    val flasher = EspFlasher(this@MainActivity, transport, ::emitLog)
                    flasher.hardReset()
                    dispatchEvent("toast", JSONObject().put("message", "Reset pulse sent").toString())
                } catch (e: Exception) {
                    emitLog("Reset ERROR: ${e.message}")
                    dispatchEvent("error", JSONObject().put("message", e.message ?: "Reset failed").toString())
                } finally {
                    busy.set(false)
                }
            }
        }

        @JavascriptInterface
        fun startMonitor(deviceId: Int, baud: Int) {
            worker.execute {
                try {
                    ensurePortOpen(if (deviceId > 0) deviceId else null, baud)
                    transport.setBaud(baud)
                    transport.purgeInput()
                    transport.monitorMode = true
                    dispatchEvent("monitorState", JSONObject().put("active", true).put("baud", baud).toString())
                } catch (e: Exception) {
                    emitLog("Monitor ERROR: ${e.message}")
                    dispatchEvent("error", JSONObject().put("message", e.message ?: "Monitor failed").toString())
                }
            }
        }

        @JavascriptInterface
        fun stopMonitor() {
            transport.monitorMode = false
            dispatchEvent("monitorState", JSONObject().put("active", false).toString())
        }

        @JavascriptInterface
        fun sendSerial(text: String) {
            worker.execute {
                try {
                    if (transport.isConnected()) {
                        transport.write(text.toByteArray(Charsets.UTF_8))
                    }
                } catch (e: Exception) {
                    emitLog("Serial TX failed: ${e.message}")
                }
            }
        }

        @JavascriptInterface
        fun pickCustomFiles() {
            runOnUiThread {
                openFilesLauncher.launch(arrayOf("*/*"))
            }
        }

        @JavascriptInterface
        fun getPickedSegmentsJson(): String {
            val arr = JSONArray()
            synchronized(pickedSegments) {
                pickedSegments.forEachIndexed { i, seg ->
                    arr.put(
                        JSONObject()
                            .put("index", i)
                            .put("name", seg.name)
                            .put("offsetHex", "0x" + seg.offset.toString(16))
                            .put("sizeBytes", seg.data.size)
                            .put("sizeHuman", BundleAndNvs.formatSizeHuman(seg.data.size.toLong()))
                    )
                }
            }
            return arr.toString()
        }

        @JavascriptInterface
        fun updateSegmentOffset(index: Int, rawOffset: String) {
            try {
                val parsed = BundleAndNvs.parseOffset(rawOffset)
                synchronized(pickedSegments) {
                    if (index in pickedSegments.indices) {
                        pickedSegments[index] = pickedSegments[index].copy(offset = parsed)
                    }
                }
                dispatchEvent("customChanged", JSONObject().toString())
            } catch (e: Exception) {
                dispatchEvent("error", JSONObject().put("message", "Invalid offset: ${e.message}").toString())
            }
        }

        @JavascriptInterface
        fun removeSegment(index: Int) {
            synchronized(pickedSegments) {
                if (index in pickedSegments.indices) pickedSegments.removeAt(index)
            }
            dispatchEvent("customChanged", JSONObject().toString())
        }

        @JavascriptInterface
        fun clearSegments() {
            synchronized(pickedSegments) { pickedSegments.clear() }
            dispatchEvent("customChanged", JSONObject().toString())
        }

        @JavascriptInterface
        fun exportCustomZip() {
            val snapshot = synchronized(pickedSegments) { pickedSegments.toList() }
            if (snapshot.isEmpty()) {
                dispatchEvent("error", JSONObject().put("message", "No segments to export").toString())
                return
            }
            pendingExportBytes = BundleAndNvs.exportZipBundle(snapshot)
            runOnUiThread { saveDocLauncher.launch("s3forge-bundle.zip") }
        }

        @JavascriptInterface
        fun exportMergedBin() {
            val snapshot = synchronized(pickedSegments) { pickedSegments.toList() }
            if (snapshot.isEmpty()) {
                dispatchEvent("error", JSONObject().put("message", "No segments to merge").toString())
                return
            }
            try {
                pendingExportBytes = BundleAndNvs.mergeSegments(snapshot)
                runOnUiThread { saveDocLauncher.launch("s3forge-merged.bin") }
            } catch (e: Exception) {
                dispatchEvent("error", JSONObject().put("message", e.message ?: "Merge error").toString())
            }
        }

        @JavascriptInterface
        fun flashNvsJson(entriesJson: String, offsetHex: String, sizeBytes: Int, deviceId: Int, baud: Int) {
            if (!busy.compareAndSet(false, true)) return
            worker.execute {
                try {
                    val entries = parseNvsEntries(entriesJson)
                    val offset = BundleAndNvs.parseOffset(offsetHex)
                    val img = BundleAndNvs.generateNvsPartition(entries, sizeBytes)
                    ensurePortOpen(if (deviceId > 0) deviceId else null)
                    val flasher = EspFlasher(this@MainActivity, transport, ::emitLog)
                    flasher.flashSegments(
                        listOf(BinarySegment("nvs.bin", offset, img)),
                        baud,
                        verifyMd5 = true,
                        eraseBeforeFlash = false
                    ) { idx, total, name, pct ->
                        dispatchEvent(
                            "progress",
                            JSONObject()
                                .put("segIndex", idx + 1)
                                .put("segCount", total)
                                .put("segName", name)
                                .put("percent", pct)
                                .toString()
                        )
                    }
                    dispatchEvent("flashDone", JSONObject().put("ok", true).put("title", "NVS Partition @ $offsetHex").toString())
                } catch (e: Exception) {
                    emitLog("NVS Flash ERROR: ${e.message}")
                    dispatchEvent("error", JSONObject().put("message", e.message ?: "NVS error").toString())
                } finally {
                    busy.set(false)
                }
            }
        }

        @JavascriptInterface
        fun exportNvsBin(entriesJson: String, sizeBytes: Int) {
            try {
                val entries = parseNvsEntries(entriesJson)
                pendingExportBytes = BundleAndNvs.generateNvsPartition(entries, sizeBytes)
                runOnUiThread { saveDocLauncher.launch("nvs.bin") }
            } catch (e: Exception) {
                dispatchEvent("error", JSONObject().put("message", e.message ?: "NVS error").toString())
            }
        }

        private fun parseNvsEntries(jsonStr: String): List<NvsEntryInput> {
            val arr = JSONArray(jsonStr)
            return List(arr.length()) { idx ->
                val obj = arr.getJSONObject(idx)
                NvsEntryInput(
                    namespace = obj.getString("namespace").trim(),
                    key = obj.getString("key").trim(),
                    kind = obj.getString("kind").trim(),
                    value = obj.getString("value")
                )
            }
        }
    }
}
