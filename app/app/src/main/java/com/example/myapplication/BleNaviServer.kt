package com.example.myapplication

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * BLE 外设（GATT Server）封装。
 *
 * 手机 App 作为外设广播 Service UUID（FFE0），ESP32-C3 作为主机扫描、连接，
 * 订阅两个 Characteristic：
 *  - FFE1：导航 JSON（NOTIFY），UTF-8 单行；
 *  - FFE2：中文 2-bit 灰度位图分块包（NOTIFY），24 字节包头 + payload。
 *
 * 两个通道的订阅者分别记录，互不影响：JSON 快照只发 FFE1 订阅者，
 * 文字位图只发 FFE2 订阅者。
 *
 * 线程模型：
 *  - start()/stop() 使用 @Synchronized 保护，避免与回调竞态；
 *  - BluetoothGattServer / BluetoothLeAdvertiser 的调用统一 post 到主线程执行；
 *  - BLE 回调（binder 线程）只更新并发容器 + 状态，UI 通过 statusListener 主线程回调；
 *  - 位图分块按 FIFO 队列每 20ms 发一包，保证同一区域的包序。
 */
class BleNaviServer(private val context: Context) {

    companion object {
        private const val TAG = "BleNaviServer"

        const val SERVICE_UUID = "0000FFE0-0000-1000-8000-00805F9B34FB"
        const val CHARACTERISTIC_UUID = "0000FFE1-0000-1000-8000-00805F9B34FB"
        const val TEXT_CHARACTERISTIC_UUID = "0000FFE2-0000-1000-8000-00805F9B34FB"

        private val SERVICE_UUID_VALUE: UUID = UUID.fromString(SERVICE_UUID)
        private val CHARACTERISTIC_UUID_VALUE: UUID = UUID.fromString(CHARACTERISTIC_UUID)
        private val TEXT_CHARACTERISTIC_UUID_VALUE: UUID = UUID.fromString(TEXT_CHARACTERISTIC_UUID)
        private val CCCD_UUID_VALUE: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        /** 快照节流：最短 250ms，窗口内保留最新一份补发 */
        private const val MIN_SEND_INTERVAL_MS = 80L

        /** 心跳间隔：无更新时每 10 秒发一次 */
        private const val HEARTBEAT_INTERVAL_MS = 10_000L

        /** JSON 通知内容上限（预留 MTU 差，防止小 MTU 下发送失败） */
        private const val MAX_NOTIFY_BYTES = 500

        /** FFE2 包头长度 */
        const val TEXT_HEADER_SIZE = 24

        /** FFE2 单包 payload 上限（24 + 480 = 504，适配 MTU 517） */
        private const val TEXT_MAX_PAYLOAD = 480

        /** FFE2 分块发送间隔，保证 ESP32 按序收包 */
        private const val TEXT_CHUNK_INTERVAL_MS = 20L

        /** 位图发送队列上限，防止极端情况下无限堆积 */
        private const val TEXT_QUEUE_LIMIT = 400

        /** 包头固定值 */
        private const val TEXT_PACKET_VERSION = 2
        private const val TEXT_PACKET_TYPE_TEXT = 1
        private const val TEXT_FLAG_LAST = 0x01
        private const val TEXT_FLAG_CLEAR = 0x02

        /** 当前系统版本需要的 BLE 相关运行时权限 */
        fun requiredPermissions(): Array<String> =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                arrayOf(Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT)
            } else {
                arrayOf(Manifest.permission.BLUETOOTH, Manifest.permission.BLUETOOTH_ADMIN)
            }

        fun hasPermissions(context: Context): Boolean =
            requiredPermissions().all { p ->
                context.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
            }
    }

    enum class Phase {
        IDLE, PERMISSION_MISSING, BLUETOOTH_OFF, ADVERTISING, CONNECTED, DISCONNECTED, STOPPED, ERROR
    }

    /** 对外可显示的状态 */
    data class BleStatus(
        val phase: Phase = Phase.IDLE,
        val deviceName: String = "-",
        val error: String? = null
    ) {
        fun uiText(): String = when (phase) {
            Phase.IDLE -> "idle"
            Phase.PERMISSION_MISSING -> "缺少权限"
            Phase.BLUETOOTH_OFF -> "蓝牙未开启"
            Phase.ADVERTISING -> "advertising"
            Phase.CONNECTED -> "connected($deviceName)"
            Phase.DISCONNECTED -> "disconnected"
            Phase.STOPPED -> "已停止"
            Phase.ERROR -> "error: ${error ?: "未知"}"
        }
    }

    private data class TextPacket(val device: BluetoothDevice, val bytes: ByteArray)

    private val mainHandler = Handler(Looper.getMainLooper())
    private val started = AtomicBoolean(false)
    private val lastNotifyAt = AtomicLong(0L)
    @Volatile
    private var pendingNotifyJson: String? = null
    private val connectedDevices = ConcurrentHashMap.newKeySet<BluetoothDevice>()

    /** FFE1（JSON）订阅者 */
    private val jsonSubscribedDevices = ConcurrentHashMap.newKeySet<BluetoothDevice>()

    /** FFE2（位图）订阅者 */
    private val textSubscribedDevices = ConcurrentHashMap.newKeySet<BluetoothDevice>()

    /** 位图分块发送队列（跨区域共用，保证先进先出） */
    private val textQueue = ArrayDeque<TextPacket>()

    @Volatile
    private var textDraining = false

    @Volatile
    private var status: BleStatus = BleStatus()

    @Volatile
    private var bluetoothManager: BluetoothManager? = null

    @Volatile
    private var adapter: BluetoothAdapter? = null

    @Volatile
    private var gattServer: BluetoothGattServer? = null

    @Volatile
    private var notifyCharacteristic: BluetoothGattCharacteristic? = null

    @Volatile
    private var textNotifyCharacteristic: BluetoothGattCharacteristic? = null

    @Volatile
    private var advertiser: BluetoothLeAdvertiser? = null

    @Volatile
    private var advertising = false

    /** 状态变化监听（主线程回调），供 UI 显示 */
    var statusListener: ((BleStatus) -> Unit)? = null

    /** FFE2 订阅成功回调（主线程），用于推送当前文字位图 */
    var textSubscribedListener: (() -> Unit)? = null

    fun currentStatus(): BleStatus = status
    val isAdvertising: Boolean get() = advertising
    val connectedDeviceName: String get() = status.deviceName
    val lastError: String? get() = status.error

    private val heartbeatTask = object : Runnable {
        override fun run() {
            if (!started.get()) return
            // 有订阅的 ESP32 且超过 10 秒没有新数据时发心跳
            if (jsonSubscribedDevices.isNotEmpty() &&
                System.currentTimeMillis() - lastNotifyAt.get() >= HEARTBEAT_INTERVAL_MS
            ) {
                tryNotify(heartbeatJson(), force = true)
            }
            mainHandler.postDelayed(this, HEARTBEAT_INTERVAL_MS)
        }
    }

    /** 位图队列泵：每 20ms 发一包，保证顺序 */
    private val textDrainTask = object : Runnable {
        override fun run() {
            val item = synchronized(textQueue) { textQueue.pollFirst() }
            if (item == null) {
                textDraining = false
                return
            }
            notifyTextPacket(item.device, item.bytes)
            mainHandler.postDelayed(this, TEXT_CHUNK_INTERVAL_MS)
        }
    }

    /** 节流期间只保留最新导航快照，窗口结束后补发。 */
    private val notifyDrainTask = object : Runnable {
        override fun run() {
            val json = pendingNotifyJson ?: return
            pendingNotifyJson = null
            notifyNow(json)
        }
    }

    /**
     * 启动广播 + GATT Server。
     * 权限/蓝牙未就绪时返回 false，并给出可显示状态；
     * 权限授予后由 MainActivity 调用本方法重试。
     */
    @Synchronized
    fun start(): Boolean {
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        bluetoothManager = manager
        val btAdapter = manager?.adapter
        if (btAdapter == null) {
            updateStatus(BleStatus(Phase.ERROR, error = "设备不支持蓝牙"))
            return false
        }
        adapter = btAdapter
        if (!hasPermissions(context)) {
            updateStatus(BleStatus(Phase.PERMISSION_MISSING, error = "缺少BLE权限"))
            return false
        }
        if (!btAdapter.isEnabled) {
            updateStatus(BleStatus(Phase.BLUETOOTH_OFF, error = "蓝牙未开启"))
            return false
        }
        if (started.get()) return true
        started.set(true)
        updateStatus(BleStatus(Phase.ADVERTISING))
        mainHandler.post {
            openServer()
            startAdvertising()
            mainHandler.removeCallbacks(heartbeatTask)
            mainHandler.postDelayed(heartbeatTask, HEARTBEAT_INTERVAL_MS)
        }
        return true
    }

    /** 停止广播 + 关闭 GATT Server，释放资源 */
    @Synchronized
    fun stop() {
        stopInternal()
        updateStatus(BleStatus(Phase.STOPPED))
    }

    /**
     * 推送导航快照（250ms 节流且保留最新一份），只发给 FFE1 订阅者。
     * 无已连接且订阅的 ESP32 时静默丢弃。
     */
    fun sendSnapshot(json: String) {
        if (!started.get()) return
        tryNotify(json, force = false)
    }

    /**
     * 推送 2-bit 灰度文字位图（FFE2），只发给位图订阅者。
     *
     * @param mask 行优先、MSB-first 的 2-bit 位图数据，长度应为 ceil(w/4)*h；
     *             当 clear=true 时忽略该参数，按协议发送 w=0/h=0/空 payload 的清屏包。
     */
    fun sendTextBitmap(
        areaId: Int,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        fgRgb565: Int,
        bgRgb565: Int,
        mask: ByteArray?,
        clear: Boolean = false
    ) {
        if (!started.get()) return
        val subscribers = textSubscribedDevices.toList()
        if (subscribers.isEmpty()) return

        val payload = if (clear) ByteArray(0) else (mask ?: ByteArray(0))
        val chunkTotal = if (payload.isEmpty()) {
            1
        } else {
            (payload.size + TEXT_MAX_PAYLOAD - 1) / TEXT_MAX_PAYLOAD
        }

        for (device in subscribers) {
            for (index in 0 until chunkTotal) {
                val from = index * TEXT_MAX_PAYLOAD
                val to = minOf(payload.size, from + TEXT_MAX_PAYLOAD)
                val chunk = if (payload.isEmpty()) ByteArray(0) else payload.copyOfRange(from, to)
                var flags = 0
                if (index == chunkTotal - 1) flags = flags or TEXT_FLAG_LAST
                if (clear) flags = flags or TEXT_FLAG_CLEAR
                val packet = buildTextPacket(
                    areaId = areaId,
                    flags = flags,
                    x = x,
                    y = y,
                    w = if (clear) 0 else w,
                    h = if (clear) 0 else h,
                    fg = fgRgb565,
                    bg = bgRgb565,
                    chunkIndex = index,
                    chunkTotal = chunkTotal,
                    payload = chunk
                )
                enqueueText(device, packet)
            }
        }
    }

    /** 组装 24 字节小端包头 + payload */
    private fun buildTextPacket(
        areaId: Int,
        flags: Int,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        fg: Int,
        bg: Int,
        chunkIndex: Int,
        chunkTotal: Int,
        payload: ByteArray
    ): ByteArray {
        val buffer = ByteBuffer.allocate(TEXT_HEADER_SIZE + payload.size)
            .order(ByteOrder.LITTLE_ENDIAN)
        buffer.put('N'.code.toByte())            // 0 魔数 'N'
        buffer.put('B'.code.toByte())            // 1 魔数 'B'
        buffer.put(TEXT_PACKET_VERSION.toByte()) // 2 版本
        buffer.put(TEXT_PACKET_TYPE_TEXT.toByte()) // 3 类型
        buffer.put(areaId.toByte())              // 4 areaId
        buffer.put(flags.toByte())               // 5 flags
        buffer.putShort(x.toShort())             // 6..7
        buffer.putShort(y.toShort())             // 8..9
        buffer.putShort(w.toShort())             // 10..11
        buffer.putShort(h.toShort())             // 12..13
        buffer.putShort(fg.toShort())            // 14..15
        buffer.putShort(bg.toShort())            // 16..17
        buffer.putShort(chunkIndex.toShort())    // 18..19
        buffer.putShort(chunkTotal.toShort())    // 20..21
        buffer.putShort(payload.size.toShort())  // 22..23
        if (payload.isNotEmpty()) buffer.put(payload)
        return buffer.array()
    }

    private fun enqueueText(device: BluetoothDevice, packet: ByteArray) {
        synchronized(textQueue) {
            while (textQueue.size >= TEXT_QUEUE_LIMIT) {
                textQueue.pollFirst()
            }
            textQueue.addLast(TextPacket(device, packet))
        }
        mainHandler.post { startTextDrain() }
    }

    private fun startTextDrain() {
        if (textDraining) return
        textDraining = true
        mainHandler.post(textDrainTask)
    }

    @SuppressLint("MissingPermission")
    private fun notifyTextPacket(device: BluetoothDevice, packet: ByteArray) {
        val server = gattServer ?: return
        val characteristic = textNotifyCharacteristic ?: return
        try {
            val result = server.notifyCharacteristicChanged(device, characteristic, false, packet)
            if (result != BluetoothGatt.GATT_SUCCESS) {
                Log.w(TAG, "text notify failed: status=$result size=${packet.size}")
            }
        } catch (e: Exception) {
            Log.w(TAG, "text notify exception: ${e.message}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun openServer() {
        val manager = bluetoothManager ?: return
        try {
            val server = manager.openGattServer(context.applicationContext, gattCallback)
            if (server == null) {
                updateStatus(BleStatus(Phase.ERROR, error = "GATT Server 创建失败"))
                stopInternal()
                return
            }

            // FFE1：导航 JSON
            val jsonCharacteristic = BluetoothGattCharacteristic(
                CHARACTERISTIC_UUID_VALUE,
                BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                0
            )
            // CCCD：ESP32 写 0x0001 开启通知，onDescriptorWriteRequest 里据此判断订阅状态
            jsonCharacteristic.addDescriptor(
                BluetoothGattDescriptor(
                    CCCD_UUID_VALUE,
                    BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
                )
            )

            // FFE2：中文 2-bit 灰度位图
            val textCharacteristic = BluetoothGattCharacteristic(
                TEXT_CHARACTERISTIC_UUID_VALUE,
                BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                0
            )
            textCharacteristic.addDescriptor(
                BluetoothGattDescriptor(
                    CCCD_UUID_VALUE,
                    BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
                )
            )

            val service = BluetoothGattService(
                SERVICE_UUID_VALUE,
                BluetoothGattService.SERVICE_TYPE_PRIMARY
            )
            service.addCharacteristic(jsonCharacteristic)
            service.addCharacteristic(textCharacteristic)
            gattServer = server
            notifyCharacteristic = jsonCharacteristic
            textNotifyCharacteristic = textCharacteristic
            if (!server.addService(service)) {
                updateStatus(BleStatus(Phase.ERROR, error = "addService 失败"))
                stopInternal()
            }
        } catch (e: Exception) {
            Log.w(TAG, "openServer failed: ${e.message}")
            updateStatus(BleStatus(Phase.ERROR, error = "GATT 初始化异常: ${e.message}"))
            stopInternal()
        }
    }

    @SuppressLint("MissingPermission")
    private fun startAdvertising() {
        val btAdapter = adapter ?: return
        val bleAdvertiser = btAdapter.bluetoothLeAdvertiser
        if (bleAdvertiser == null) {
            updateStatus(BleStatus(Phase.ERROR, error = "设备不支持BLE广播"))
            stopInternal()
            return
        }
        advertiser = bleAdvertiser
        try {
            val settings = AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                .setConnectable(true)
                .build()
            val data = AdvertiseData.Builder()
                .setIncludeDeviceName(false)
                .addServiceUuid(ParcelUuid(SERVICE_UUID_VALUE))
                .build()
            bleAdvertiser.startAdvertising(settings, data, advertiseCallback)
        } catch (e: Exception) {
            Log.w(TAG, "startAdvertising failed: ${e.message}")
            updateStatus(BleStatus(Phase.ERROR, error = "广播启动异常: ${e.message}"))
            stopInternal()
        }
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settings: AdvertiseSettings?) {
            advertising = true
            Log.i(TAG, "advertising started")
            updateStatus(if (connectedDevices.isEmpty()) BleStatus(Phase.ADVERTISING) else connectedStatus())
        }

        override fun onStartFailure(errorCode: Int) {
            advertising = false
            Log.w(TAG, "advertising failed: $errorCode")
            updateStatus(BleStatus(Phase.ERROR, error = "广播失败(code=$errorCode)"))
        }
    }

    private val gattCallback = object : BluetoothGattServerCallback() {

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    connectedDevices.add(device)
                    Log.i(TAG, "connected: ${deviceNameOf(device)}")
                    updateStatus(connectedStatus())
                    // 连接成功且 JSON 订阅已开启时立即推送一次 connected
                    if (jsonSubscribedDevices.contains(device)) {
                        sendConnected(device)
                    }
                }

                BluetoothProfile.STATE_DISCONNECTED -> {
                    connectedDevices.remove(device)
                    jsonSubscribedDevices.remove(device)
                    textSubscribedDevices.remove(device)
                    Log.i(TAG, "disconnected: ${deviceNameOf(device)}")
                    updateStatus(
                        if (connectedDevices.isEmpty()) BleStatus(Phase.DISCONNECTED) else connectedStatus()
                    )
                }
            }
        }

        override fun onServiceAdded(status: Int, service: BluetoothGattService?) {
            Log.i(TAG, "service added: status=$status")
            if (status != BluetoothGatt.GATT_SUCCESS) {
                updateStatus(BleStatus(Phase.ERROR, error = "Service 添加失败"))
            }
        }

        // ESP32 写入 CCCD 开启/关闭通知 -> 按 characteristic 区分 JSON / 位图订阅
        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray
        ) {
            if (descriptor.uuid == CCCD_UUID_VALUE) {
                val enabled = value.isNotEmpty() &&
                    (value[0].toInt() and 0x01 != 0 || value[0].toInt() and 0x02 != 0)
                val characteristicUuid = try {
                    descriptor.characteristic?.uuid
                } catch (e: Exception) {
                    null
                }
                if (characteristicUuid == TEXT_CHARACTERISTIC_UUID_VALUE) {
                    if (enabled) {
                        val added = textSubscribedDevices.add(device)
                        Log.i(TAG, "text bitmap subscribed by ${deviceNameOf(device)}")
                        if (added) {
                            mainHandler.post { textSubscribedListener?.invoke() }
                        }
                    } else {
                        textSubscribedDevices.remove(device)
                        Log.i(TAG, "text bitmap unsubscribed by ${deviceNameOf(device)}")
                    }
                } else {
                    if (enabled) {
                        jsonSubscribedDevices.add(device)
                        Log.i(TAG, "json notify subscribed by ${deviceNameOf(device)}")
                        // 连接成功且订阅开启后立即推送一次 connected
                        if (connectedDevices.contains(device)) {
                            sendConnected(device)
                        }
                    } else {
                        jsonSubscribedDevices.remove(device)
                        Log.i(TAG, "json notify unsubscribed by ${deviceNameOf(device)}")
                    }
                }
            }
            if (responseNeeded) {
                try {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                } catch (e: Exception) {
                    Log.w(TAG, "sendResponse failed: ${e.message}")
                }
            }
        }

        // 通知发送结果（仅日志，实际订阅状态以 onDescriptorWriteRequest 为准）
        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            Log.i(TAG, "notification result: ${deviceNameOf(device)} status=$status")
        }

        // 本阶段只支持 NOTIFY，读取直接返回不支持，避免客户端等待超时
        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic
        ) {
            try {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, 0, null)
            } catch (e: Exception) {
                Log.w(TAG, "read response failed: ${e.message}")
            }
        }
    }

    /** 连接确认/心跳：带手机时间，ESP32 待机页也能显示当前时间 */
    private fun heartbeatJson(): String {
        val now = System.currentTimeMillis()
        val clock = SimpleDateFormat("HH:mm", Locale.US).format(Date(now))
        return "{\"v\":2,\"ts\":$now,\"clock\":\"$clock\",\"status\":\"connected\"}"
    }

    private fun sendConnected(device: BluetoothDevice) {
        tryNotify(heartbeatJson(), force = true)
    }

    private fun tryNotify(json: String, force: Boolean) {
        if (jsonSubscribedDevices.isEmpty()) return
        if (force) {
            mainHandler.removeCallbacks(notifyDrainTask)
            pendingNotifyJson = null
            notifyNow(json)
            return
        }
        pendingNotifyJson = json
        mainHandler.removeCallbacks(notifyDrainTask)
        val wait = (MIN_SEND_INTERVAL_MS -
            (System.currentTimeMillis() - lastNotifyAt.get())).coerceAtLeast(0L)
        mainHandler.postDelayed(notifyDrainTask, wait)
    }

    private fun notifyNow(json: String) {
        if (jsonSubscribedDevices.isEmpty()) return
        val now = System.currentTimeMillis()
        lastNotifyAt.set(now)
        for (device in jsonSubscribedDevices) {
            doNotify(device, json)
        }
    }

    @SuppressLint("MissingPermission")
    private fun doNotify(device: BluetoothDevice, json: String) {
        mainHandler.post {
            val server = gattServer ?: return@post
            val characteristic = notifyCharacteristic ?: return@post
            val bytes = TrafficPilotWireBudget.forSend(json, System.currentTimeMillis())
                .toByteArray(Charsets.UTF_8)
            if (bytes.size > MAX_NOTIFY_BYTES) {
                Log.w(TAG, "notification too large: ${bytes.size} bytes, dropping")
                return@post
            }
            try {
                val status = server.notifyCharacteristicChanged(device, characteristic, false, bytes)
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    Log.w(TAG, "notifyCharacteristicChanged failed: status=$status")
                }
            } catch (e: Exception) {
                Log.w(TAG, "notify failed: ${e.message}")
            }
        }
    }

    private fun connectedStatus(): BleStatus {
        val device = connectedDevices.firstOrNull()
        return BleStatus(Phase.CONNECTED, deviceName = deviceNameOf(device))
    }

    private fun deviceNameOf(device: BluetoothDevice?): String {
        if (device == null) return "-"
        return try {
            val name = device.name
            if (!name.isNullOrBlank()) name else device.address ?: "-"
        } catch (e: Exception) {
            "-"
        }
    }

    private fun stopInternal() {
        started.set(false)
        mainHandler.removeCallbacks(heartbeatTask)
        mainHandler.removeCallbacks(textDrainTask)
        mainHandler.removeCallbacks(notifyDrainTask)
        pendingNotifyJson = null
        textDraining = false
        synchronized(textQueue) { textQueue.clear() }
        mainHandler.post {
            stopAdvertisingInternal()
            closeServerInternal()
            adapter = null
            bluetoothManager = null
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopAdvertisingInternal() {
        val bleAdvertiser = advertiser
        advertiser = null
        if (bleAdvertiser != null) {
            try {
                if (hasPermissions(context)) {
                    bleAdvertiser.stopAdvertising(advertiseCallback)
                } else {
                    bleAdvertiser.stopAdvertising(null)
                }
            } catch (e: Exception) {
                Log.w(TAG, "stopAdvertising failed: ${e.message}")
            }
        }
        advertising = false
    }

    private fun closeServerInternal() {
        mainHandler.removeCallbacks(notifyDrainTask)
        pendingNotifyJson = null
        val server = gattServer
        gattServer = null
        notifyCharacteristic = null
        textNotifyCharacteristic = null
        if (server != null) {
            try {
                server.clearServices()
                server.close()
            } catch (e: Exception) {
                Log.w(TAG, "close server failed: ${e.message}")
            }
        }
        connectedDevices.clear()
        jsonSubscribedDevices.clear()
        textSubscribedDevices.clear()
        synchronized(textQueue) { textQueue.clear() }
        textDraining = false
    }

    private fun updateStatus(newStatus: BleStatus) {
        status = newStatus
        statusListener?.let { listener ->
            mainHandler.post { listener(newStatus) }
        }
    }
}
