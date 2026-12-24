package com.roundmap.link175

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import androidx.core.content.ContextCompat
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque
import java.util.UUID

/**
 * Dedicated BLE GATT client for the 1.75" NaviRelay-175 receiver (FFE0 / FFE1 JSON / FFE2 binary).
 */
class BleDisplayClient(
    private val context: Context,
    private val onStatus: (connected: Boolean, scanning: Boolean, status: String, name: String, addr: String) -> Unit,
    private val onScanList: (List<ScannedDisplay>) -> Unit,
    private val onRemoteControl: (String) -> Unit = {},
    private val onLiveMapDispatched: (ByteArray) -> Unit = {}
) {
    companion object {
        private const val TAG = "RoundBle"
        val SERVICE_UUID: UUID = UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb")
        val CHAR_JSON_UUID: UUID = UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb")
        val CHAR_BIN_UUID: UUID = UUID.fromString("0000ffe2-0000-1000-8000-00805f9b34fb")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        private const val MAX_JSON_BYTES = 500
        private const val CHUNK_PAYLOAD = 480
        private const val SCAN_TIMEOUT_MS = 10_000L
        private const val CONNECT_TIMEOUT_MS = 12_000L
        private const val WRITE_PACE_MS = 10L
        private const val BUSY_RETRY_MS = 14L
        private const val MAX_BUSY_RETRIES = 6
        private const val MAX_CONSECUTIVE_WRITE_FAILURES = 10
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val adapter: BluetoothAdapter? get() = btManager?.adapter
    private val scanner: BluetoothLeScanner? get() = adapter?.bluetoothLeScanner

    private var gatt: BluetoothGatt? = null
    private var jsonChar: BluetoothGattCharacteristic? = null
    private var binChar: BluetoothGattCharacteristic? = null
    private var jsonWriteType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
    private var binWriteType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE

    @Volatile var isConnected = false
        private set
    @Volatile var isScanning = false
        private set
    @Volatile var connectedName = ""
        private set
    @Volatile var connectedAddress = ""
        private set

    private var autoConnectMatch = false
    private var preferredAddress = ""
    private val discovered = LinkedHashMap<String, ScannedDisplay>()
    private val writeLock = Any()
    private var pendingJson: ByteArray? = null
    private var jsonBusyRetries = 0
    private val binQueue = ArrayDeque<ByteArray>()
    private var binBusyRetries = 0
    private var consecutiveWriteFailures = 0
    private var draining = false
    private var lastDrainWasJson = false

    private val connectTimeoutTask = Runnable {
        if (!isConnected && gatt != null) {
            Log.w(TAG, "connectGatt timeout (${CONNECT_TIMEOUT_MS}ms) -> resetting GATT")
            disconnectInternal(notify = true, statusText = "连接超时，正在重试...")
        }
    }

    private val stopScanTask = Runnable {
        if (!isScanning) return@Runnable
        stopScanInternal()
        if (!isConnected) {
            publishStatus(false, false, if (discovered.isEmpty()) "未发现 1.75″ 圆屏，请确认已通电" else "扫描完成，请选择设备")
        }
    }

    // Unified serialized GATT writer: FFE1 JSON always takes priority over FFE2 binary,
    // and Android 13+ ERROR_GATT_WRITE_REQUEST_BUSY triggers automatic retry without losing theme/brightness updates.
    private val drainTask = object : Runnable {
        override fun run() {
            if (!isConnected) {
                synchronized(writeLock) { draining = false }
                return
            }
            val (jsonBytes, frontIsLiveMap) = synchronized(writeLock) {
                val j = pendingJson
                val front = binQueue.peekFirst()
                val lm = front != null && front.size >= 4 &&
                    front[0] == 0x4E.toByte() && front[1] == 0x42.toByte() &&
                    front[2] == 2.toByte() && front[3] == 2.toByte()
                j to lm
            }
            // Alternate JSON and LiveMap packets so high-rate navigation JSON never starves LiveMap frames!
            val sendJsonFirst = jsonBytes != null && !(frontIsLiveMap && lastDrainWasJson)
            if (sendJsonFirst) {
                val ch = jsonChar
                val ok = if (ch != null) writeCompat(ch, jsonBytes!!, jsonWriteType) else false
                if (ok) {
                    synchronized(writeLock) {
                        if (pendingJson === jsonBytes) pendingJson = null
                        jsonBusyRetries = 0
                        consecutiveWriteFailures = 0
                        lastDrainWasJson = true
                    }
                    scheduleNextDrain(WRITE_PACE_MS)
                } else {
                    var zombie = false
                    val retry = synchronized(writeLock) {
                        jsonBusyRetries++
                        if (jsonBusyRetries <= MAX_BUSY_RETRIES) true
                        else {
                            if (pendingJson === jsonBytes) pendingJson = null
                            jsonBusyRetries = 0
                            consecutiveWriteFailures++
                            zombie = consecutiveWriteFailures >= MAX_CONSECUTIVE_WRITE_FAILURES
                            false
                        }
                    }
                    if (zombie) {
                        Log.w(TAG, "BLE zombie link detected ($consecutiveWriteFailures write failures) -> reconnecting")
                        disconnectInternal(notify = true, statusText = "蓝牙通道异常，正在重连...")
                        return
                    }
                    scheduleNextDrain(if (retry) BUSY_RETRY_MS else WRITE_PACE_MS)
                }
                return
            }

            val pkt = synchronized(writeLock) { binQueue.peekFirst() }
            if (pkt == null) {
                synchronized(writeLock) { draining = false }
                return
            }
            val ch = binChar
            val ok = if (ch != null) writeCompat(ch, pkt, binWriteType) else false
            if (ok) {
                val isLiveMap = pkt.size >= 4 && pkt[0] == 0x4E.toByte() && pkt[1] == 0x42.toByte() &&
                    pkt[2] == 2.toByte() && pkt[3] == 2.toByte()
                synchronized(writeLock) {
                    if (binQueue.peekFirst() === pkt) binQueue.pollFirst()
                    binBusyRetries = 0
                    consecutiveWriteFailures = 0
                    lastDrainWasJson = false
                }
                if (isLiveMap) onLiveMapDispatched(pkt)
                scheduleNextDrain(WRITE_PACE_MS)
            } else {
                var zombie = false
                val retry = synchronized(writeLock) {
                    binBusyRetries++
                    if (binBusyRetries <= 2) true
                    else {
                        if (binQueue.peekFirst() === pkt) binQueue.pollFirst()
                        binBusyRetries = 0
                        consecutiveWriteFailures++
                        zombie = consecutiveWriteFailures >= MAX_CONSECUTIVE_WRITE_FAILURES
                        false
                    }
                }
                if (zombie) {
                    Log.w(TAG, "BLE zombie bin link detected ($consecutiveWriteFailures write failures) -> reconnecting")
                    disconnectInternal(notify = true, statusText = "蓝牙通道异常，正在重连...")
                    return
                }
                scheduleNextDrain(if (retry) BUSY_RETRY_MS else WRITE_PACE_MS)
            }
        }
    }

    private fun scheduleNextDrain(delayMs: Long) {
        val hasMore = synchronized(writeLock) {
            val m = isConnected && (pendingJson != null || binQueue.isNotEmpty())
            if (!m) draining = false
            m
        }
        if (hasMore) {
            mainHandler.postDelayed(drainTask, delayMs)
        }
    }

    private fun triggerDrain() {
        val shouldStart = synchronized(writeLock) {
            if (!draining && isConnected) {
                draining = true
                true
            } else false
        }
        if (shouldStart) {
            mainHandler.post(drainTask)
        }
    }

    fun hasBlePermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }
    }

    @SuppressLint("MissingPermission")
    fun startScan(autoConnect: Boolean, savedAddress: String = "") {
        if (!hasBlePermissions()) {
            publishStatus(false, false, "需要蓝牙连接与扫描权限")
            return
        }
        val adp = adapter
        if (adp == null || !adp.isEnabled) {
            publishStatus(false, false, "请先开启手机蓝牙")
            return
        }
        stopScanInternal()
        autoConnectMatch = autoConnect
        preferredAddress = savedAddress.trim()
        discovered.clear()
        onScanList(emptyList())

        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE_UUID)).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        try {
            scanner?.startScan(listOf(filter), settings, scanCallback)
            isScanning = true
            publishStatus(isConnected, true, "正在搜索 1.75″ 圆屏...")
            mainHandler.removeCallbacks(stopScanTask)
            mainHandler.postDelayed(stopScanTask, SCAN_TIMEOUT_MS)
        } catch (e: Exception) {
            Log.w(TAG, "startScan error: ${e.message}")
            publishStatus(false, false, "蓝牙扫描失败")
        }
    }

    @SuppressLint("MissingPermission")
    fun connectByAddress(address: String, displayName: String = "NaviRelay-175") {
        if (!hasBlePermissions()) {
            publishStatus(false, false, "需要蓝牙连接权限")
            return
        }
        val adp = adapter ?: return
        if (!adp.isEnabled) {
            publishStatus(false, false, "请先开启手机蓝牙")
            return
        }
        val device = try { adp.getRemoteDevice(address) } catch (_: Exception) { null } ?: return
        stopScanInternal()
        disconnectInternal(notify = false)
        connectedName = displayName.ifBlank { "NaviRelay-175" }
        connectedAddress = address
        publishStatus(false, false, "正在连接 $connectedName...")
        try {
            gatt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            } else {
                device.connectGatt(context, false, gattCallback)
            }
            mainHandler.removeCallbacks(connectTimeoutTask)
            mainHandler.postDelayed(connectTimeoutTask, CONNECT_TIMEOUT_MS)
        } catch (e: Exception) {
            Log.w(TAG, "connectGatt error: ${e.message}")
            publishStatus(false, false, "连接失败")
        }
    }

    fun disconnect() {
        stopScanInternal()
        disconnectInternal(notify = true)
    }

    fun sendJson(json: String): Boolean {
        if (!isConnected || jsonChar == null) return false
        val bytes = json.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_JSON_BYTES) return false
        synchronized(writeLock) {
            pendingJson = bytes
            jsonBusyRetries = 0
        }
        triggerDrain()
        return true
    }

    fun sendLiveMapPacket(packet: ByteArray) {
        if (!isConnected || binChar == null) return
        if (packet.size < 24 || packet.size > 504) return
        synchronized(writeLock) {
            val it = binQueue.iterator()
            while (it.hasNext()) {
                val b = it.next()
                if (b.size >= 4 && b[0] == 0x4E.toByte() && b[1] == 0x42.toByte() &&
                    b[2] == 2.toByte() && b[3] == 2.toByte()
                ) {
                    it.remove()
                }
            }
            // Always place the latest LiveMap vector frame at the FRONT of binQueue so it is never stalled behind bitmap chunks
            binQueue.addFirst(packet)
        }
        triggerDrain()
    }

    fun sendTextBitmap(
        areaId: Int,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        fgRgb565: Int,
        bgRgb565: Int,
        mask: ByteArray?,
        clear: Boolean
    ): Boolean {
        if (!isConnected || binChar == null) return false
        if (clear || mask == null || mask.isEmpty()) {
            enqueueBin(buildTextPacket(areaId, 0x03, x, y, 0, 0, fgRgb565, bgRgb565, 0, 1, ByteArray(0)))
            return true
        }
        val total = (mask.size + CHUNK_PAYLOAD - 1) / CHUNK_PAYLOAD
        for (i in 0 until total) {
            val start = i * CHUNK_PAYLOAD
            val end = minOf(mask.size, start + CHUNK_PAYLOAD)
            val flags = if (i == total - 1) 0x01 else 0x00
            enqueueBin(
                buildTextPacket(areaId, flags, x, y, w, h, fgRgb565, bgRgb565, i, total, mask.copyOfRange(start, end))
            )
        }
        return true
    }

    private fun buildTextPacket(
        areaId: Int,
        flags: Int,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        fg: Int,
        bg: Int,
        chunkIdx: Int,
        chunkTotal: Int,
        payload: ByteArray
    ): ByteArray {
        val bb = ByteBuffer.allocate(24 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
        bb.put(0x4E.toByte()).put(0x42.toByte()) // "NB"
        bb.put(2).put(1) // v2, type=1 text bitmap
        bb.put(areaId.toByte()).put(flags.toByte())
        bb.putShort(x.toShort()).putShort(y.toShort())
        bb.putShort(w.toShort()).putShort(h.toShort())
        bb.putShort(fg.toShort()).putShort(bg.toShort())
        bb.putShort(chunkIdx.toShort()).putShort(chunkTotal.toShort())
        bb.putShort(payload.size.toShort())
        bb.put(payload)
        return bb.array()
    }

    private fun enqueueBin(pkt: ByteArray) {
        synchronized(writeLock) { binQueue.addLast(pkt) }
        triggerDrain()
    }

    @SuppressLint("MissingPermission")
    private fun writeCompat(ch: BluetoothGattCharacteristic, bytes: ByteArray, type: Int): Boolean {
        val g = gatt ?: return false
        return try {
            ch.writeType = type
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeCharacteristic(ch, bytes, type) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                run {
                    ch.value = bytes
                    g.writeCharacteristic(ch)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "write error: ${e.message}")
            false
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopScanInternal() {
        mainHandler.removeCallbacks(stopScanTask)
        if (isScanning) {
            try { scanner?.stopScan(scanCallback) } catch (_: Exception) {}
            isScanning = false
        }
    }

    @SuppressLint("MissingPermission")
    private fun disconnectInternal(notify: Boolean, statusText: String = "未连接") {
        synchronized(writeLock) {
            pendingJson = null
            jsonBusyRetries = 0
            binQueue.clear()
            binBusyRetries = 0
            consecutiveWriteFailures = 0
            draining = false
        }
        mainHandler.removeCallbacks(drainTask)
        mainHandler.removeCallbacks(connectTimeoutTask)
        isConnected = false
        jsonChar = null
        binChar = null
        try { gatt?.disconnect() } catch (_: Exception) {}
        try { gatt?.close() } catch (_: Exception) {}
        gatt = null
        if (notify) publishStatus(false, false, statusText)
    }

    private fun publishStatus(conn: Boolean, scan: Boolean, text: String) {
        mainHandler.post {
            onStatus(conn, scan, text, connectedName, connectedAddress)
        }
    }

    private val scanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val dev = result.device ?: return
            val addr = dev.address ?: return
            val name = result.scanRecord?.deviceName ?: dev.name ?: "NaviRelay-175"
            discovered[addr] = ScannedDisplay(name, addr, result.rssi)
            val list = discovered.values.sortedByDescending { it.rssi }
            mainHandler.post { onScanList(list) }

            if (autoConnectMatch && !isConnected) {
                val matchPreferred = preferredAddress.isNotEmpty() && addr.equals(preferredAddress, ignoreCase = true)
                val matchName = preferredAddress.isEmpty() && name.contains("NaviRelay", ignoreCase = true)
                if (matchPreferred || matchName) {
                    autoConnectMatch = false
                    connectByAddress(addr, name)
                }
            }
        }

        override fun onScanFailed(errorCode: Int) {
            isScanning = false
            publishStatus(false, false, "扫描出错($errorCode)")
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                mainHandler.removeCallbacks(connectTimeoutTask)
                try { g.requestMtu(517) } catch (_: Exception) { g.discoverServices() }
            } else {
                mainHandler.post { disconnectInternal(notify = true) }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            Log.i(TAG, "MTU=$mtu status=$status")
            try { g.discoverServices() } catch (_: Exception) {}
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                mainHandler.post { disconnectInternal(notify = true) }
                return
            }
            val svc = g.getService(SERVICE_UUID)
            val cj = svc?.getCharacteristic(CHAR_JSON_UUID)
            val cb = svc?.getCharacteristic(CHAR_BIN_UUID)
            if (cj == null || cb == null) {
                mainHandler.post { disconnectInternal(notify = true) }
                return
            }
            jsonChar = cj
            binChar = cb
            jsonWriteType = if ((cj.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0)
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            binWriteType = if ((cb.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0)
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            // Enable FFE1 notifications so the 1.75" screen can stream 2-finger pinch zoom back to phone
            if ((cj.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) {
                try {
                    g.setCharacteristicNotification(cj, true)
                    val cccd = cj.getDescriptor(CCCD_UUID)
                    if (cccd != null) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                        } else {
                            @Suppress("DEPRECATION")
                            run {
                                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                                g.writeDescriptor(cccd)
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "enable FFE1 notify error: ${e.message}")
                }
            }
            try { g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) } catch (_: Exception) {}
            isConnected = true
            publishStatus(true, false, "已连接 $connectedName")
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (characteristic.uuid == CHAR_JSON_UUID && value.isNotEmpty()) {
                val txt = String(value, Charsets.UTF_8)
                mainHandler.post { onRemoteControl(txt) }
            }
        }

        @Deprecated("Deprecated in API 33")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU && characteristic.uuid == CHAR_JSON_UUID) {
                val value = characteristic.value ?: return
                if (value.isNotEmpty()) {
                    val txt = String(value, Charsets.UTF_8)
                    mainHandler.post { onRemoteControl(txt) }
                }
            }
        }
    }
}
