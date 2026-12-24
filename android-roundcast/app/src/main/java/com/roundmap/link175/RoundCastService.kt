package com.roundmap.link175

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InterruptedIOException
import java.io.PushbackInputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream

/**
 * Independent Foreground Service for 圆屏路网 (1.75" Round AMOLED LiveMap + AMap AIDL Navigation).
 */
class RoundCastService : Service(), SensorEventListener {

    companion object {
        private const val CHANNEL_ID = "roundcast_175"
        private const val NOTIF_ID = 2001
        private const val TICK_MS = 1000L
        private const val JSON_MIN_GAP_MS = 200L
        private const val LIVEMAP_TURN_GAP_MS = 160L
        private const val LIVEMAP_MIN_GAP_MS = 350L
        private const val LIVEMAP_KEEPALIVE_MS = 2500L

        data class StepDeltaResult(
            val stepRightDm: Int = 0,
            val stepFwdDm: Int = 0,
            val hasStepDelta: Boolean = false,
            val samePosRefresh: Boolean = false
        )

        /**
         * Computes conservative, single-source, non-backtracking inter-packet displacement for the 1.75"
         * SE(2) motion engine. Returns hasStepDelta=false on stationary/heading-only refreshes, source
         * switches (AMAP_NAV <-> GPS_LIVE), or backward coordinate jumps so the receiver never snaps
         * or collapses its glide speed on zero-displacement frames.
         */
        fun computeStepDelta(
            prevLat: Double,
            prevLon: Double,
            prevSource: PoseSource,
            prevElapMs: Long,
            lat: Double,
            lon: Double,
            source: PoseSource,
            headingDeg: Double,
            nowElapMs: Long
        ): StepDeltaResult {
            if (!prevLat.isFinite() || !prevLon.isFinite() || !lat.isFinite() || !lon.isFinite()) {
                return StepDeltaResult()
            }
            if (prevSource == PoseSource.NONE || source == PoseSource.NONE || prevSource != source) {
                return StepDeltaResult()
            }
            val dtMs = nowElapMs - prevElapMs
            if (dtMs !in 1L..3500L) return StepDeltaResult()
            val mPerLon = 111_320.0 * kotlin.math.cos(Math.toRadians(lat))
            val dE = (lon - prevLon) * mPerLon
            val dN = (lat - prevLat) * 111_320.0
            val distM = kotlin.math.hypot(dE, dN)
            if (distM < 0.6) {
                return StepDeltaResult(hasStepDelta = false, samePosRefresh = true)
            }
            if (dtMs < 120L || distM > 320.0) return StepDeltaResult()
            val hRad = Math.toRadians(((headingDeg % 360.0) + 360.0) % 360.0)
            val sinH = kotlin.math.sin(hRad)
            val cosH = kotlin.math.cos(hRad)
            val fwdM = dE * sinH + dN * cosH
            val rightM = dE * cosH - dN * sinH
            // Reject spurious backward coordinate jumps (e.g. GPS/map-match jitter) from feeding stepDelta
            if (fwdM < -1.5) return StepDeltaResult()
            return StepDeltaResult(
                stepRightDm = kotlin.math.round(rightM * 10.0).toInt().coerceIn(-32000, 32000),
                stepFwdDm = kotlin.math.round(fwdM * 10.0).toInt().coerceIn(-32000, 32000),
                hasStepDelta = true,
                samePosRefresh = false
            )
        }

        /**
         * Slow low-pass + hysteresis filter for dynamic speed-zoom so minor 50<->65 km/h speed jitter
         * never causes accordion zoom-in/out stretching on the 1.75" road network.
         */
        class ZoomSpeedSmoother {
            private var smoothedKph = -1.0
            private var lockedZoomSpeedKph = 0.0
            private var lockedPpm = -1.0
            private var lastElapMs = 0L
            private var lastRadiusM = -1
            private var lastZoomX100 = -1

            fun reset() {
                smoothedKph = -1.0
                lockedZoomSpeedKph = 0.0
                lockedPpm = -1.0
                lastElapMs = 0L
                lastRadiusM = -1
                lastZoomX100 = -1
            }

            fun update(
                rawSpeedKph: Double,
                nowElapMs: Long,
                zoomX100: Int,
                baseCityRadiusM: Int
            ): Double {
                val clampedSpd = rawSpeedKph.coerceIn(0.0, 200.0)
                if (smoothedKph < 0.0 || lastElapMs <= 0L || nowElapMs < lastElapMs || (nowElapMs - lastElapMs) > 15_000L) {
                    smoothedKph = clampedSpd
                } else {
                    val dtSec = ((nowElapMs - lastElapMs) / 1000.0).coerceIn(0.05, 5.0)
                    val alpha = 1.0 - kotlin.math.exp(-dtSec / 6.0)
                    smoothedKph += (clampedSpd - smoothedKph) * alpha
                }
                lastElapMs = nowElapMs
                val scale = (zoomX100.coerceIn(40, 260)) / 100.0
                val candPpm = LiveMapFrameEncoder.pixelsPerMeter(smoothedKph, baseCityRadiusM) * scale
                val configChanged = (baseCityRadiusM != lastRadiusM) || (zoomX100 != lastZoomX100)
                if (configChanged || lockedPpm <= 0.0 ||
                    kotlin.math.abs(candPpm - lockedPpm) / lockedPpm >= 0.03
                ) {
                    lockedPpm = candPpm
                    lockedZoomSpeedKph = smoothedKph
                    lastRadiusM = baseCityRadiusM
                    lastZoomX100 = zoomX100
                }
                return lockedZoomSpeedKph
            }
        }
        private const val BITMAP_RESEND_MS = 30_000L
        private const val WAKELOCK_RENEW_MS = 30 * 60_000L
        private const val WAKELOCK_LEASE_MS = 2 * 3600_000L
        private const val COLOR_WHITE = 0xFFFFFFFF.toInt()
        private const val COLOR_DARK_TEXT = 0xFF0F221A.toInt()
        private const val COLOR_BG_DARK = 0xFF000000.toInt()
        private const val COLOR_BG_LIGHT = 0xFFECFAFE.toInt()

        /**
         * Ensures FFE1 JSON payload always fits inside BleDisplayClient.MAX_JSON_BYTES (500 UTF-8 bytes)
         * by progressively shedding lower-priority fields without ever losing core TBT guidance.
         */
        fun fitJsonToBudget(js: JSONObject, maxBytes: Int = 500): String {
            var s = js.toString()
            if (s.toByteArray(Charsets.UTF_8).size <= maxBytes) return s
            val trimOrder = arrayOf(
                "status", "road", "next_road", "lane_rec_dir", "lane_opt", "lane_arrow", "lane_n",
                "lane_cur", "cam_n", "cam_d", "spd_limit_d", "osm_sig_ttl_ms", "lights", "lat", "lon"
            )
            for (key in trimOrder) {
                if (js.has(key)) {
                    js.remove(key)
                    s = js.toString()
                    if (s.toByteArray(Charsets.UTF_8).size <= maxBytes) return s
                }
            }
            return s
        }
    }

    inner class LocalBinder : Binder() {
        val service: RoundCastService get() = this@RoundCastService
    }

    private val binder = LocalBinder()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val clockFmt = SimpleDateFormat("HH:mm", Locale.US)

    private val _state = MutableStateFlow(RoundCastUiState())
    val state: StateFlow<RoundCastUiState> = _state.asStateFlow()

    private lateinit var prefs: RoundDisplayPrefs
    private lateinit var bleClient: BleDisplayClient
    private lateinit var pcmapRepo: OfflinePcmapRepository
    private lateinit var openFreeMap: OpenFreeMapTileStore
    private lateinit var amapBridge: AmapAidlBridge
    private val mapDownloadExec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "RoundMapDownload").apply { isDaemon = true }
    }
    private val mapDownloadCancel = AtomicBoolean(false)
    private var locationManager: LocationManager? = null
    private var sensorManager: SensorManager? = null
    private var wakeLock: PowerManager.WakeLock? = null

    @Volatile private var offlineRoadStore: OfflineRoadMapStore? = null
    @Volatile private var signalStore: SignalApproachStore? = null
    private val signalMatcher = SignalApproachMatcher()

    private var settings = RoundCastSettings()
    private var tripMeters = 0.0
    private var lastTripLat = Double.NaN
    private var lastTripLon = Double.NaN
    private var lastTripMs = 0L

    private var lastGpsLat = Double.NaN
    private var lastGpsLon = Double.NaN
    private var lastGpsAcc = Double.NaN
    private var lastGpsSpeedMps = -1.0
    private var lastGpsBearing = Double.NaN
    private var lastGpsElapsedMs = 0L

    private var lastFallbackLat = Double.NaN
    private var lastFallbackLon = Double.NaN
    private var lastFallbackAcc = Double.NaN
    private var lastFallbackElapsedMs = 0L

    private var compassDeg = 0.0
    private var compassSin = 0.0
    private var compassCos = 1.0
    private var hasCompass = false
    private val rotMatrix = FloatArray(9)
    private val remappedRotMatrix = FloatArray(9)
    private val orientAngles = FloatArray(3)
    private val motionStabilizer = MapMotionStabilizer()

    private var userDisconnected = false
    private var locationSubscribed = false
    private var lastWakeLockRenewElap = 0L
    private var lastLiveMapPushElap = 0L
    private var lastMapLat = Double.NaN
    private var lastMapLon = Double.NaN
    private var lastMapHdg = Double.NaN
    private var lastMapZoom = -1
    private var lastMapPpm = -1.0
    private var lastMapLamp = -1
    private var lastMapRawCount = -1
    private var lastMapRouteCount = -1
    // Anchor of the last LiveMap frame actually transmitted over BLE (never corrupted by queue eviction!)
    private var dispatchedMapLat = Double.NaN
    private var dispatchedMapLon = Double.NaN
    private var dispatchedMapSource = PoseSource.NONE
    private var dispatchedMapElap = 0L
    private var pendingMapPkt: ByteArray? = null
    private var pendingMapLat = Double.NaN
    private var pendingMapLon = Double.NaN
    private var pendingMapSource = PoseSource.NONE
    private var pendingMapElap = 0L
    private var pendingMapSamePos = false
    private val zoomSpeedSmoother = ZoomSpeedSmoother()
    private var lastJsonPushElap = 0L
    private var lastJsonNavActive = false
    private var lastJsonAct = -1
    private var lastJsonTlS = -1L
    private var lastJsonTbar = ""
    private var lastJsonLimit = -1
    private var lastConflictCheckElap = 0L
    private var cachedPortableCastConflict = false
    private var lastPushedRoutePathId = 0L
    private var lastPushedRouteSegs = 0
    private var themeRev = 0
    private var brightRev = 0
    private var layoutRev = 0
    private var fovRev = 0
    private var lastMapRadiusM = 0
    private var targetReceiverPage = ReceiverPage.HOME
    private var userZoomX100 = 100

    private val lastBmpText = arrayOfNulls<String>(5) // indices 1..4
    private val lastBmpAt = LongArray(5)
    private val lastBmpDark = arrayOfNulls<Boolean>(5)
    private var wasNavActivePushed = false

    private val autoRetryTask = Runnable {
        if (!userDisconnected && !bleClient.isConnected && bleClient.hasBlePermissions()) {
            bleClient.startScan(autoConnect = true, savedAddress = settings.savedAddress)
        }
    }

    private val tickTask = object : Runnable {
        override fun run() {
            onServiceTick(forceLiveMap = false, forceBitmaps = false)
            mainHandler.postDelayed(this, TICK_MS)
        }
    }

    private val gpsListener = object : LocationListener {
        override fun onLocationChanged(loc: Location) {
            if (!loc.latitude.isFinite() || !loc.longitude.isFinite()) return
            if (loc.latitude == 0.0 && loc.longitude == 0.0) return
            val now = SystemClock.elapsedRealtime()
            if (loc.provider == LocationManager.GPS_PROVIDER) {
                val acc = if (loc.hasAccuracy()) loc.accuracy.toDouble() else 25.0
                val hadGoodGpsRecently = !lastGpsLat.isNaN() &&
                    (now - lastGpsElapsedMs) in 0L..60_000L &&
                    lastGpsAcc.isFinite() && lastGpsAcc <= 30.0
                if (hadGoodGpsRecently && acc > 60.0) {
                    return // Ignore coarse indoor multipath GPS spike
                }
                lastGpsLat = loc.latitude
                lastGpsLon = loc.longitude
                lastGpsAcc = acc
                lastGpsSpeedMps = if (loc.hasSpeed()) loc.speed.toDouble() else 0.0
                if (loc.hasBearing() && lastGpsSpeedMps >= MapMotionStabilizer.DRIVING_SPEED_MPS && acc <= 35.0) {
                    lastGpsBearing = loc.bearing.toDouble()
                }
                lastGpsElapsedMs = now
                accumulateTrip(loc.latitude, loc.longitude, lastGpsAcc, now)
                onServiceTick(forceLiveMap = false, forceBitmaps = false)
            } else {
                lastFallbackLat = loc.latitude
                lastFallbackLon = loc.longitude
                lastFallbackAcc = if (loc.hasAccuracy()) loc.accuracy.toDouble() else 50.0
                lastFallbackElapsedMs = now
                val hasRecentGps = !lastGpsLat.isNaN() && (now - lastGpsElapsedMs) in 0L..60_000L
                if (!hasRecentGps) {
                    onServiceTick(forceLiveMap = false, forceBitmaps = false)
                }
            }
        }

        override fun onProviderDisabled(provider: String) = Unit
        override fun onProviderEnabled(provider: String) = Unit
        @Deprecated("Legacy callback")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        prefs = RoundDisplayPrefs(this)
        settings = prefs.loadSettings()
        tripMeters = prefs.loadTripMeters()
        locationManager = getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as? SensorManager

        createNotificationChannel()
        enterForegroundSafe()

        pcmapRepo = OfflinePcmapRepository(File(filesDir, "pcmap_maps"))
        openFreeMap = OpenFreeMapTileStore(
            cacheDir = File(cacheDir, "openfreemap_z14"),
            onTileLoaded = { mainHandler.post { onServiceTick(forceLiveMap = true, forceBitmaps = false) } },
            offlinePcmapLookup = { x, y -> pcmapRepo.lookupTileBytes(x, y) }
        )
        loadOfflineStores()

        amapBridge = AmapAidlBridge(this) { _ ->
            onServiceTick(forceLiveMap = false, forceBitmaps = false)
        }
        amapBridge.start()

        bleClient = BleDisplayClient(
            context = this,
            onStatus = { connected, scanning, statusText, name, addr ->
                if (connected && addr.isNotEmpty() && (settings.savedAddress != addr || settings.savedName != name)) {
                    settings = settings.copy(savedAddress = addr, savedName = name)
                    prefs.saveSettings(settings)
                }
                _state.value = _state.value.copy(
                    bleConnected = connected,
                    bleScanning = scanning,
                    bleStatus = statusText,
                    connectedDeviceName = if (connected) name else "",
                    connectedDeviceAddress = if (connected) addr else "",
                    settings = settings
                )
                updateNotification(statusText)
                updateWakeLock(connected)
                if (connected) {
                    for (i in 1..4) lastBmpText[i] = null
                    lastMapLat = Double.NaN
                    lastMapLon = Double.NaN
                    lastMapPpm = -1.0
                    dispatchedMapLat = Double.NaN
                    dispatchedMapLon = Double.NaN
                    dispatchedMapSource = PoseSource.NONE
                    dispatchedMapElap = 0L
                    pendingMapPkt = null
                    zoomSpeedSmoother.reset()
                    userZoomX100 = 100
                    targetReceiverPage = ReceiverPage.HOME
                    _state.value = _state.value.copy(receiverPage = ReceiverPage.HOME)
                    mainHandler.removeCallbacks(autoRetryTask)
                    mainHandler.postDelayed({ onServiceTick(forceLiveMap = true, forceBitmaps = true, forceJson = true) }, 350L)
                } else if (!userDisconnected && !scanning) {
                    userZoomX100 = 100
                    targetReceiverPage = ReceiverPage.HOME
                    _state.value = _state.value.copy(receiverPage = ReceiverPage.HOME)
                    mainHandler.removeCallbacks(autoRetryTask)
                    mainHandler.postDelayed(autoRetryTask, 3000L)
                }
            },
            onScanList = { list ->
                _state.value = _state.value.copy(scannedDevices = list)
            },
            onRemoteControl = { msg ->
                try {
                    val obj = JSONObject(msg)
                    if (obj.has("zoom")) {
                        val z = obj.optInt("zoom", 100).coerceIn(40, 260)
                        if (z != userZoomX100) {
                            userZoomX100 = z
                            onServiceTick(forceLiveMap = true, forceBitmaps = false, forceJson = false)
                        }
                    }
                    if (obj.has("page")) {
                        val rp = ReceiverPage.fromWire(obj.optString("page"))
                        targetReceiverPage = rp
                        _state.value = _state.value.copy(receiverPage = rp)
                    }
                } catch (_: Exception) {}
            },
            onLiveMapDispatched = { sentPkt ->
                if (sentPkt === pendingMapPkt) {
                    if (!pendingMapSamePos || dispatchedMapLat.isNaN()) {
                        dispatchedMapLat = pendingMapLat
                        dispatchedMapLon = pendingMapLon
                        dispatchedMapSource = pendingMapSource
                        dispatchedMapElap = pendingMapElap
                    }
                }
            }
        )

        refreshPermissionsAndSensors()
        _state.value = _state.value.copy(
            settings = settings,
            tripDistanceMeters = tripMeters,
            cachedTileCount = openFreeMap.cachedDiskTileCount()
        )
        mainHandler.post(tickTask)

        if (bleClient.hasBlePermissions()) {
            if (settings.savedAddress.isNotEmpty()) {
                bleClient.connectByAddress(settings.savedAddress, settings.savedName.ifBlank { "NaviRelay-175" })
            } else {
                bleClient.startScan(autoConnect = true)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        stopLocationUpdates()
        try { sensorManager?.unregisterListener(this) } catch (_: Exception) {}
        amapBridge.stop()
        bleClient.disconnect()
        openFreeMap.close()
        offlineRoadStore?.close()
        signalStore?.close()
        mapDownloadCancel.set(true)
        mapDownloadExec.shutdownNow()
        updateWakeLock(false)
        super.onDestroy()
    }

    // ---------- Public UI Commands ----------

    fun refreshPermissionsAndSensors() {
        val hasLoc = hasLocationPermission()
        val hasBle = bleClient.hasBlePermissions()
        _state.value = _state.value.copy(hasLocationPermission = hasLoc, hasBluetoothPermission = hasBle)
        enterForegroundSafe()
        if (hasLoc) startLocationUpdates() else stopLocationUpdates()
        startCompassSensor()
        amapBridge.reconnectNow(forceRebind = false)
        cachedPortableCastConflict = AmapAidlBridge.isPortableCastEnabled(this)
        lastConflictCheckElap = SystemClock.elapsedRealtime()
        if (hasBle && !bleClient.isConnected && !bleClient.isScanning && !userDisconnected) {
            bleClient.startScan(autoConnect = true, savedAddress = settings.savedAddress)
        }
    }

    fun openAmapApp() {
        try {
            val intent = packageManager.getLaunchIntentForPackage(AmapAidlBridge.AMAP_PACKAGE)
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(intent)
                mainHandler.postDelayed({ amapBridge.probeStatusIfBound() }, 2500L)
            }
        } catch (_: Exception) {}
    }

    fun reconnectAmap() {
        amapBridge.reconnectNow(forceRebind = true)
    }

    fun startConnectOrScan(autoConnect: Boolean = true) {
        userDisconnected = false
        bleClient.startScan(autoConnect = autoConnect, savedAddress = if (autoConnect) settings.savedAddress else "")
    }

    fun connectDevice(device: ScannedDisplay) {
        userDisconnected = false
        bleClient.connectByAddress(device.address, device.name)
    }

    fun disconnectDevice() {
        userDisconnected = true
        mainHandler.removeCallbacks(autoRetryTask)
        bleClient.disconnect()
    }

    fun unbindSavedDevice() {
        userDisconnected = true
        mainHandler.removeCallbacks(autoRetryTask)
        bleClient.disconnect()
        settings = settings.copy(savedAddress = "", savedName = "")
        prefs.saveSettings(settings)
        _state.value = _state.value.copy(settings = settings)
    }

    fun switchReceiverPage(page: ReceiverPage) {
        targetReceiverPage = page
        layoutRev++
        if (page == ReceiverPage.NAV_MAP && settings.screenLayout != ScreenLayoutMode.LIVEMAP) {
            settings = settings.copy(screenLayout = ScreenLayoutMode.LIVEMAP)
            prefs.saveSettings(settings)
        } else if (page == ReceiverPage.CLASSIC && settings.screenLayout != ScreenLayoutMode.CLASSIC) {
            settings = settings.copy(screenLayout = ScreenLayoutMode.CLASSIC)
            prefs.saveSettings(settings)
        }
        _state.value = _state.value.copy(receiverPage = page, settings = settings)
        onServiceTick(
            forceLiveMap = (page == ReceiverPage.NAV_MAP),
            forceBitmaps = (page == ReceiverPage.CLASSIC || page == ReceiverPage.NAV_MAP),
            forceJson = true
        )
    }

    fun sendReturnStandby() {
        switchReceiverPage(ReceiverPage.HOME)
    }

    fun resetTripDistance() {
        tripMeters = 0.0
        lastTripLat = Double.NaN
        lastTripLon = Double.NaN
        prefs.saveTripMeters(0.0)
        _state.value = _state.value.copy(tripDistanceMeters = 0.0)
    }

    fun updateSettings(transform: (RoundCastSettings) -> RoundCastSettings) {
        val prev = settings
        val next = transform(prev)
        settings = next
        prefs.saveSettings(next)
        _state.value = _state.value.copy(settings = next)

        val themeChanged = prev.screenDisplayMode != next.screenDisplayMode ||
            prev.dayStartMinute != next.dayStartMinute ||
            prev.nightStartMinute != next.nightStartMinute
        val brightChanged = prev.screenBrightness != next.screenBrightness
        val screenLayoutChanged = prev.screenLayout != next.screenLayout
        val standbyChanged = prev.classicStandby != next.classicStandby
        val layoutChanged = screenLayoutChanged || standbyChanged
        val mapChanged = prev.mapSourceMode != next.mapSourceMode
        val fovChanged = prev.mapViewRadiusM != next.mapViewRadiusM

        if (themeChanged) themeRev++
        if (brightChanged) brightRev++
        if (fovChanged) {
            userZoomX100 = 100
            fovRev++
        }
        if (screenLayoutChanged) {
            targetReceiverPage = if (next.screenLayout == ScreenLayoutMode.CLASSIC) {
                ReceiverPage.CLASSIC
            } else {
                ReceiverPage.NAV_MAP
            }
            layoutRev++
            _state.value = _state.value.copy(receiverPage = targetReceiverPage)
        } else if (standbyChanged) {
            targetReceiverPage = if (next.classicStandby == ClassicStandbyMode.TRAFFIC_CRUISE) {
                ReceiverPage.CRUISE
            } else {
                ReceiverPage.HOME
            }
            layoutRev++
            _state.value = _state.value.copy(receiverPage = targetReceiverPage)
        }

        when {
            themeChanged || layoutChanged -> onServiceTick(forceLiveMap = true, forceBitmaps = true, forceJson = true)
            fovChanged -> onServiceTick(forceLiveMap = true, forceBitmaps = false, forceJson = true)
            mapChanged -> onServiceTick(forceLiveMap = true, forceBitmaps = false, forceJson = false)
            brightChanged -> onServiceTick(forceLiveMap = false, forceBitmaps = false, forceJson = true)
            else -> Unit // APP-only theme change does not need BLE traffic
        }
    }

    fun clearOnlineTileCache() {
        openFreeMap.clearCache()
        _state.value = _state.value.copy(cachedTileCount = 0)
        onServiceTick(forceLiveMap = true, forceBitmaps = false)
    }

    fun fetchProvinceCatalog() {
        mapDownloadCancel.set(false)
        _state.value = _state.value.copy(
            offlineDownloadUi = OfflineDownloadUiState(
                phase = OfflineDownloadPhase.FETCHING_CATALOG,
                statusText = "正在连接 github.com"
            )
        )
        mapDownloadExec.execute {
            try {
                val catalog = pcmapRepo.fetchCatalog { mapDownloadCancel.get() }
                mainHandler.post {
                    _state.value = _state.value.copy(
                        offlineDownloadUi = OfflineDownloadUiState(
                            phase = OfflineDownloadPhase.CATALOG_READY,
                            statusText = "版本 ${catalog.date} · 共 ${catalog.provinces.size} 个省级离线包",
                            catalog = catalog
                        )
                    )
                }
            } catch (e: InterruptedIOException) {
                mainHandler.post {
                    _state.value = _state.value.copy(offlineDownloadUi = OfflineDownloadUiState())
                }
            } catch (e: Exception) {
                mainHandler.post {
                    _state.value = _state.value.copy(
                        offlineDownloadUi = OfflineDownloadUiState(
                            phase = OfflineDownloadPhase.ERROR,
                            errorMessage = e.message ?: "无法连接 github.com 获取省份列表"
                        )
                    )
                }
            }
        }
    }

    fun downloadProvinceMap(province: ProvinceMapItem, onResult: (Boolean, String) -> Unit = { _, _ -> }) {
        val catalog = _state.value.offlineDownloadUi.catalog ?: run {
            onResult(false, "省份清单未就绪，请重新获取")
            return
        }
        mapDownloadCancel.set(false)
        _state.value = _state.value.copy(
            offlineDownloadUi = OfflineDownloadUiState(
                phase = OfflineDownloadPhase.DOWNLOADING,
                statusText = "正在连接 github.com...",
                catalog = catalog,
                activeProvinceName = province.name,
                downloadedBytes = 0L,
                totalBytes = province.bytes
            )
        )
        mapDownloadExec.execute {
            try {
                val installed = pcmapRepo.downloadProvince(
                    catalog = catalog,
                    province = province,
                    isCancelled = { mapDownloadCancel.get() },
                    onProgress = { dl, total ->
                        mainHandler.post {
                            val cur = _state.value.offlineDownloadUi
                            if (cur.phase == OfflineDownloadPhase.DOWNLOADING) {
                                _state.value = _state.value.copy(
                                    offlineDownloadUi = cur.copy(
                                        statusText = if (dl >= total) "正在校验 SHA-256..." else "正在下载...",
                                        downloadedBytes = dl,
                                        totalBytes = total
                                    )
                                )
                            }
                        }
                    }
                )
                openFreeMap.invalidateRamCache()
                mainHandler.post {
                    refreshOfflineRoadSummary()
                    _state.value = _state.value.copy(
                        offlineDownloadUi = OfflineDownloadUiState(
                            phase = OfflineDownloadPhase.CATALOG_READY,
                            statusText = "版本 ${catalog.date} · 共 ${catalog.provinces.size} 个省级离线包",
                            catalog = catalog
                        )
                    )
                    onServiceTick(forceLiveMap = true, forceBitmaps = false)
                    onResult(true, "已下载 ${installed.name}（${OfflinePcmapRepository.formatFileSize(installed.bytes)}）")
                }
            } catch (e: InterruptedIOException) {
                mainHandler.post {
                    _state.value = _state.value.copy(
                        offlineDownloadUi = OfflineDownloadUiState(
                            phase = OfflineDownloadPhase.CATALOG_READY,
                            catalog = catalog
                        )
                    )
                    onResult(false, "已取消下载")
                }
            } catch (e: Exception) {
                mainHandler.post {
                    _state.value = _state.value.copy(
                        offlineDownloadUi = OfflineDownloadUiState(
                            phase = OfflineDownloadPhase.ERROR,
                            catalog = catalog,
                            errorMessage = e.message ?: "离线地图下载失败"
                        )
                    )
                    onResult(false, "下载失败：${e.message}")
                }
            }
        }
    }

    fun cancelOfflineDownload() {
        mapDownloadCancel.set(true)
    }

    fun resetOfflineDownloadUi() {
        mapDownloadCancel.set(true)
        _state.value = _state.value.copy(offlineDownloadUi = OfflineDownloadUiState())
    }

    fun deleteDownloadedProvince(id: String): Boolean {
        val ok = pcmapRepo.deleteProvince(id)
        if (ok) {
            openFreeMap.invalidateRamCache()
            refreshOfflineRoadSummary()
            onServiceTick(forceLiveMap = true, forceBitmaps = false)
        }
        return ok
    }

    fun updateNationwideSignals(onResult: (Boolean, String) -> Unit = { _, _ -> }) {
        mapDownloadCancel.set(false)
        _state.value = _state.value.copy(
            offlineDownloadUi = OfflineDownloadUiState(
                phase = OfflineDownloadPhase.DOWNLOADING,
                statusText = "正在连接 github.com...",
                activeProvinceName = "全国红绿灯路口库",
                downloadedBytes = 0L,
                totalBytes = 0L
            )
        )
        mapDownloadExec.execute {
            try {
                val target = File(File(filesDir, "offline_maps"), "user-signals.als1")
                val meta = pcmapRepo.downloadNationwideSignals(
                    targetAlsFile = target,
                    isCancelled = { mapDownloadCancel.get() },
                    onProgress = { dl, total ->
                        mainHandler.post {
                            val cur = _state.value.offlineDownloadUi
                            if (cur.phase == OfflineDownloadPhase.DOWNLOADING) {
                                _state.value = _state.value.copy(
                                    offlineDownloadUi = cur.copy(
                                        statusText = if (total > 0 && dl >= total) "正在校验与解压..." else "正在下载...",
                                        downloadedBytes = dl,
                                        totalBytes = total
                                    )
                                )
                            }
                        }
                    }
                )
                mainHandler.post {
                    loadOfflineStores()
                    _state.value = _state.value.copy(offlineDownloadUi = OfflineDownloadUiState())
                    onServiceTick(forceLiveMap = true, forceBitmaps = false)
                    onResult(true, "已更新全国红绿灯库（${meta.date}，${formatRecordCount(meta.recordCount)}）")
                }
            } catch (e: InterruptedIOException) {
                mainHandler.post {
                    _state.value = _state.value.copy(offlineDownloadUi = OfflineDownloadUiState())
                    onResult(false, "已取消更新")
                }
            } catch (e: Exception) {
                mainHandler.post {
                    _state.value = _state.value.copy(
                        offlineDownloadUi = OfflineDownloadUiState(
                            phase = OfflineDownloadPhase.ERROR,
                            errorMessage = e.message ?: "无法从 github.com 更新红绿灯路口库"
                        )
                    )
                    onResult(false, "更新失败：${e.message}")
                }
            }
        }
    }

    private fun formatRecordCount(n: Int): String =
        if (n >= 10_000) String.format(Locale.US, "%.1f万条", n / 10_000.0) else "${n}条"

    fun importOfflineFile(uri: Uri, isSignalFile: Boolean): Pair<Boolean, String> {
        val dir = File(filesDir, "offline_maps").apply { mkdirs() }
        val target = File(dir, if (isSignalFile) "user-signals.als1" else "user-roads.alr1")
        val tmp = File(dir, "${target.name}.tmp")
        return try {
            if (!isSignalFile) {
                // Auto-detect PCMAP001 (.pcmap) vs ALR1 (.alr1) by magic bytes
                val magic = ByteArray(8)
                val magicLen = contentResolver.openInputStream(uri)?.use { it.read(magic) } ?: 0
                if (magicLen == 8 && magic.contentEquals(PcmapArchiveReader.MAGIC)) {
                    val displayName = uri.lastPathSegment?.substringAfterLast('/') ?: "offline-map.pcmap"
                    val imported = contentResolver.openInputStream(uri)?.use { inp ->
                        pcmapRepo.importLocalPcmap(inp, displayName)
                    } ?: return false to "无法读取所选 .pcmap 文件"
                    openFreeMap.invalidateRamCache()
                    refreshOfflineRoadSummary()
                    onServiceTick(forceLiveMap = true, forceBitmaps = false)
                    return true to "已导入离线地图 ${imported.name}（${imported.tileCount} 块瓦片）"
                }
            }
            contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(tmp).use { output -> input.copyTo(output) }
            } ?: return false to "无法读取所选文件"
            if (isSignalFile) {
                val test = SignalApproachStore.open(tmp) ?: run { tmp.delete(); return false to "不是有效的 .als1 路口库" }
                val cnt = test.recordCount; test.close()
                if (target.exists()) target.delete(); tmp.renameTo(target)
                loadOfflineStores()
                onServiceTick(forceLiveMap = true, forceBitmaps = false)
                true to "已导入路口库（${cnt} 条接近记录）"
            } else {
                val test = OfflineRoadMapStore.open(tmp) ?: run { tmp.delete(); return false to "不是有效的 .pcmap 或 .alr1 离线地图" }
                val cnt = test.segmentCount; test.close()
                if (target.exists()) target.delete(); tmp.renameTo(target)
                loadOfflineStores()
                onServiceTick(forceLiveMap = true, forceBitmaps = false)
                true to "已导入离线地图（${cnt} 条路段）"
            }
        } catch (e: Exception) {
            tmp.delete()
            false to "导入失败：${e.message}"
        }
    }

    // ---------- Core Tick & BLE Push ----------

    private fun onServiceTick(
        forceLiveMap: Boolean,
        forceBitmaps: Boolean,
        forceJson: Boolean = false
    ) {
        val nowElap = SystemClock.elapsedRealtime()
        val nowWall = System.currentTimeMillis()
        seedLastKnownIfNeeded(nowElap)

        val amap = amapBridge.current()
        val navActive = amap.isNavFresh(nowWall, nowElap)
        val amapLocAgeMs = amap.locationAgeMs(nowWall, nowElap)
        if (bleClient.isConnected || navActive) {
            if (wakeLock?.isHeld != true || (nowElap - lastWakeLockRenewElap) >= WAKELOCK_RENEW_MS) {
                updateWakeLock(true)
            }
        }
        val gpsAgeMs = if (!lastGpsLat.isNaN()) (nowElap - lastGpsElapsedMs).coerceAtLeast(0L) else Long.MAX_VALUE
        val fallbackAgeMs = if (!lastFallbackLat.isNaN()) (nowElap - lastFallbackElapsedMs).coerceAtLeast(0L) else Long.MAX_VALUE

        val pose = motionStabilizer.update(
            nowElapMs = nowElap,
            navActive = navActive,
            amapLat = amap.latWgs84,
            amapLon = amap.lonWgs84,
            amapHeadingDeg = amap.headingDeg,
            amapSpeedKph = amap.speedKph,
            amapLocAgeMs = amapLocAgeMs,
            gpsLat = lastGpsLat,
            gpsLon = lastGpsLon,
            gpsAccM = lastGpsAcc,
            gpsSpeedMps = lastGpsSpeedMps,
            gpsBearingDeg = lastGpsBearing,
            gpsAgeMs = gpsAgeMs,
            fallbackLat = lastFallbackLat,
            fallbackLon = lastFallbackLon,
            fallbackAccM = lastFallbackAcc,
            fallbackAgeMs = fallbackAgeMs,
            hasCompass = hasCompass,
            compassDeg = compassDeg
        )
        val lat = pose.lat
        val lon = pose.lon
        val acc = pose.accuracyM
        val speedKph = pose.speedKph
        val heading = pose.headingDeg
        val gpsFresh = pose.source == PoseSource.GPS_LIVE || pose.source == PoseSource.GPS_HOLD
        val amapLocFresh = pose.source == PoseSource.AMAP_NAV
        val fallbackFresh = pose.source == PoseSource.FALLBACK_NET

        // 1. Static OSM traffic-signal approach match
        val sigMatch = if ((pose.source == PoseSource.GPS_LIVE || (navActive && amapLocFresh)) &&
            signalStore != null && !lat.isNaN()
        ) {
            signalMatcher.update(
                store = signalStore,
                lat = lat,
                lon = lon,
                headingDeg = heading,
                speedMps = if (speedKph >= 0.0) speedKph / 3.6 else 0.0,
                accuracyM = acc,
                nowMs = nowElap
            )
        } else {
            signalMatcher.current(nowElap)
        }

        // 2. Resolve road segments according to user's 4-mode MapSourceMode
        var rawRoads: List<RoadSegment> = emptyList()
        var roadsAreGcj02 = false
        var nearestRoadName: String? = null
        var mapStatusText = "等待定位"

        val zoomSpeedKph = zoomSpeedSmoother.update(
            rawSpeedKph = speedKph.coerceAtLeast(0.0),
            nowElapMs = nowElap,
            zoomX100 = userZoomX100,
            baseCityRadiusM = settings.mapViewRadiusM
        )
        val effMapPpm = LiveMapFrameEncoder.pixelsPerMeter(zoomSpeedKph, settings.mapViewRadiusM) * (userZoomX100 / 100.0)

        if (!lat.isNaN() && !lon.isNaN()) {
            val offlineStore = offlineRoadStore
            val onlineQueryRadiusM = (260.0 / effMapPpm.coerceAtLeast(0.12)).coerceIn(520.0, 1200.0)
            when (settings.mapSourceMode) {
                MapSourceMode.ONLINE_ONLY -> {
                    val r = openFreeMap.queryNearby(
                        lat, lon, onlineQueryRadiusM, heading,
                        allowNetwork = true, preferOfflinePcmap = false, allowOfflinePcmap = false
                    )
                    rawRoads = r.segments; nearestRoadName = r.nearestRoadName; mapStatusText = openFreeMap.lastStatus
                }
                MapSourceMode.OFFLINE_ONLY -> {
                    val r = openFreeMap.queryNearby(
                        lat, lon, onlineQueryRadiusM, heading,
                        allowNetwork = false, preferOfflinePcmap = true, allowOfflinePcmap = true
                    )
                    if (r.segments.isNotEmpty()) {
                        rawRoads = r.segments; nearestRoadName = r.nearestRoadName; mapStatusText = openFreeMap.lastStatus
                    } else if (offlineStore != null) {
                        rawRoads = offlineStore.queryNearbyWgs84(lat, lon); roadsAreGcj02 = offlineStore.isGcj02
                        mapStatusText = "离线地图 (${rawRoads.size}条候选)"
                    } else {
                        mapStatusText = openFreeMap.lastStatus
                    }
                }
                MapSourceMode.ONLINE_FIRST -> {
                    val r = openFreeMap.queryNearby(
                        lat, lon, onlineQueryRadiusM, heading,
                        allowNetwork = true, preferOfflinePcmap = false, allowOfflinePcmap = true
                    )
                    if (r.segments.isNotEmpty()) {
                        rawRoads = r.segments; nearestRoadName = r.nearestRoadName; mapStatusText = openFreeMap.lastStatus
                    } else if (offlineStore != null) {
                        rawRoads = offlineStore.queryNearbyWgs84(lat, lon); roadsAreGcj02 = offlineStore.isGcj02
                        mapStatusText = "离线兜底 · ${openFreeMap.lastStatus}"
                    } else {
                        mapStatusText = openFreeMap.lastStatus
                    }
                }
                MapSourceMode.OFFLINE_FIRST -> {
                    val r = openFreeMap.queryNearby(
                        lat, lon, onlineQueryRadiusM, heading,
                        allowNetwork = true, preferOfflinePcmap = true, allowOfflinePcmap = true
                    )
                    if (r.segments.isNotEmpty()) {
                        rawRoads = r.segments; nearestRoadName = r.nearestRoadName; mapStatusText = openFreeMap.lastStatus
                    } else if (offlineStore != null) {
                        rawRoads = offlineStore.queryNearbyWgs84(lat, lon); roadsAreGcj02 = offlineStore.isGcj02
                        mapStatusText = "离线地图优先"
                    } else {
                        mapStatusText = openFreeMap.lastStatus
                    }
                }
            }
        }

        val currentRoad = when {
            navActive && amap.road.isNotBlank() && amap.road != "-" -> amap.road
            !nearestRoadName.isNullOrBlank() -> nearestRoadName!!
            rawRoads.isNotEmpty() -> "无名道路"
            else -> "等待道路"
        }

        // 3. Push BLE FFE1 JSON + FFE2 bitmaps + FFE2 LiveMap
        var pushedSegs = _state.value.liveSegmentCount
        val screenDark = settings.effectiveScreenDark()
        if (bleClient.isConnected) {
            val routeProgress = if (navActive) {
                AmapAidlBridge.analyzeRouteProgress(
                    routeSegments = amap.routeSegmentsWgs84,
                    latWgs84 = lat,
                    lonWgs84 = lon,
                    headingDeg = heading,
                    remainMeters = amap.remainMeters,
                    knownTotalMeters = amap.routeTotalMeters
                )
            } else {
                null
            }
            val tlFresh = navActive && amap.isTrafficLightFresh(nowWall, nowElap)
            val js = JSONObject()
            js.put("v", 2)
            js.put("ts", nowWall)
            js.put("clock", clockFmt.format(Date(nowWall)))
            js.put("amap_connected", if (amap.amapConnected) 1 else 0)
            js.put("status", if (navActive) "高德导航中" else "圆屏路网在线")
            js.put("nav_active", if (navActive) 1 else 0)
            js.put("arrived", if (amap.arrived) 1 else 0)
            if (amap.arrived && amap.arrivalEventMs > 0L) js.put("arrival_event", amap.arrivalEventMs)
            if (amap.explicitEnd && !navActive && !amap.arrived) js.put("nav_end", 1)
            js.put("theme_mode", if (screenDark) "dark" else "light")
            if (themeRev > 0) js.put("theme_rev", themeRev)
            js.put("nav_style", settings.effectiveNavStyleWire())
            js.put("ui_layout", targetReceiverPage.wire)
            js.put("layout_rev", layoutRev)
            js.put("bright", settings.screenBrightness)
            if (brightRev > 0) js.put("bright_rev", brightRev)
            if (fovRev > 0) js.put("fov_rev", fovRev)

            val (effNavLim, effNavLimDist, effNavLimSrc) = if (navActive) {
                amap.effectiveSpeedLimitDetail(nowElap)
            } else {
                Triple(-1, -1L, "")
            }
            val (effCruiseLim, effCruiseLimDist) = if (navActive) {
                effNavLim to effNavLimDist
            } else {
                amap.effectiveCruiseSpeedLimit(nowElap)
            }

            if (navActive) {
                js.put("road", currentRoad.take(8))
                js.put("next_road", amap.nextRoad.ifBlank { "-" }.take(8))
                js.put("act", amap.maneuverId)
                js.put("next_m", amap.nextMeters)
                js.put("dist_m", amap.remainMeters)
                if (routeProgress != null && routeProgress.totalMeters > 0L) {
                    js.put("total_m", routeProgress.totalMeters)
                }
                if (routeProgress != null && routeProgress.tbar.isNotEmpty()) {
                    js.put("tbar", routeProgress.tbar)
                }
                js.put("time_s", amap.remainSeconds)
                js.put("eta", amap.eta)
                js.put("spd", speedKph.coerceAtLeast(0.0))
                js.put("lights", amap.lightCount)
                js.put("spd_limit", effNavLim)
                js.put("spd_limit_d", effNavLimDist)
                js.put("cam_n", amap.cameraCount)
                js.put("cam_d", amap.cameraDistM)
                if (tlFresh) {
                    js.put("tl_s", amap.trafficLightSeconds)
                    js.put("tl_status", amap.trafficLightStatus)
                } else {
                    js.put("tl_s", -1)
                    js.put("tl_status", -1)
                }
                if (amap.laneArrows.isNotEmpty()) {
                    js.put("lane_n", amap.laneArrows.size)
                    js.put("lane_arrow", JSONArray().apply { amap.laneArrows.forEach { put(it) } })
                    js.put("lane_opt", JSONArray().apply { amap.laneOpt.forEach { put(it) } })
                    js.put("lane_rec_dir", JSONArray().apply { amap.laneRecDir.forEach { put(it) } })
                    js.put("lane_cur", amap.laneCur)
                }
            }
            // Always supply cruise speed & fused speed limit (both nav & cruise) so 巡航页 & 导航页
            // consistently display the speed-limit badge and 1.15x quadratic overspeed red edge-glow ring.
            if (speedKph >= 0.0) {
                js.put("cr_spd", (speedKph * 10.0).toInt().coerceIn(0, 2000))
                js.put("cr_ttl_ms", 3000)
            }
            if (effCruiseLim in 1..200) {
                js.put("cr_lim", effCruiseLim)
                js.put("cr_lim_ttl_ms", 5000)
            } else {
                js.put("cr_lim", -1)
                js.put("cr_lim_ttl_ms", 0)
            }
            if (amap.cameraDistM in 1L..500L) {
                js.put("cr_cam", amap.cameraDistM.toInt())
                js.put("cr_cam_ttl", 5000)
            } else {
                js.put("cr_cam", -1)
                js.put("cr_cam_ttl", 0)
            }

            if (sigMatch != null) {
                js.put("osm_sig_d", sigMatch.distanceM)
                js.put("osm_sig_ttl_ms", sigMatch.remainingTtlMs.coerceIn(1000L, 4000L))
            } else {
                js.put("osm_sig_d", -1)
                js.put("osm_sig_ttl_ms", 0)
            }
            if (!lat.isNaN() && !lon.isNaN()) {
                js.put("lat", lat)
                js.put("lon", lon)
                js.put("hdg", heading)
            }
            val tlNow = if (tlFresh) amap.trafficLightSeconds else -1L
            val tbarNow = routeProgress?.tbar.orEmpty()
            val needJsonNow = forceJson || forceLiveMap || forceBitmaps ||
                navActive != lastJsonNavActive ||
                amap.maneuverId != lastJsonAct ||
                tlNow != lastJsonTlS ||
                tbarNow != lastJsonTbar ||
                effCruiseLim != lastJsonLimit ||
                (nowElap - lastJsonPushElap >= JSON_MIN_GAP_MS)
            if (needJsonNow) {
                lastJsonPushElap = nowElap
                lastJsonNavActive = navActive
                lastJsonAct = amap.maneuverId
                lastJsonTlS = tlNow
                lastJsonTbar = tbarNow
                lastJsonLimit = effCruiseLim
                bleClient.sendJson(fitJsonToBudget(js))
            }

            // Push navigation text bitmaps (area 1 = current road, area 2 = next road)
            if (navActive) {
                wasNavActivePushed = true
                pushRoadBitmap(1, currentRoad, 20f, 220, 22, screenDark, forceBitmaps, nowWall)
                pushRoadBitmap(2, amap.nextRoad, 20f, 180, 24, screenDark, forceBitmaps, nowWall)
            } else {
                if (currentRoad.isNotBlank() && currentRoad != "等待道路") {
                    pushRoadBitmap(1, currentRoad, 20f, 220, 22, screenDark, forceBitmaps, nowWall)
                }
                if (wasNavActivePushed) {
                    wasNavActivePushed = false
                    clearRoadBitmap(2)
                }
            }

            // Push LiveMap vector roads + remaining un-driven route track + area 4 road name
            val activeRouteSegs = if (navActive) {
                routeProgress?.remainingSegments ?: amap.routeSegmentsWgs84
            } else {
                emptyList()
            }
            val routeTrackChanged = (navActive && activeRouteSegs.isNotEmpty() &&
                (amap.routePathId != lastPushedRoutePathId || lastPushedRouteSegs == 0)) ||
                (!navActive && lastPushedRouteSegs > 0)
            val liveLamp = if (tlFresh) amap.trafficLightStatus else 0
            val movedMeters = if (!lastMapLat.isNaN() && !lastMapLon.isNaN()) {
                GeoMath.haversineMeters(lastMapLat, lastMapLon, lat, lon)
            } else {
                Double.MAX_VALUE
            }
            val posMoved = movedMeters >= 0.6
            val headingDeltaNow = if (lastMapHdg.isNaN()) 0.0 else GeoMath.headingDeltaDeg(heading, lastMapHdg)
            val ppmChanged = lastMapPpm <= 0.0 || kotlin.math.abs(effMapPpm - lastMapPpm) / lastMapPpm >= 0.02
            val mapInputsChanged = lastMapLat.isNaN() || lastMapLon.isNaN() || lastMapHdg.isNaN() ||
                posMoved ||
                headingDeltaNow >= 1.2 ||
                userZoomX100 != lastMapZoom ||
                settings.mapViewRadiusM != lastMapRadiusM ||
                ppmChanged ||
                liveLamp != lastMapLamp ||
                rawRoads.size != lastMapRawCount ||
                activeRouteSegs.size != lastMapRouteCount
            val minMapGapMs = if (headingDeltaNow >= 2.5 || (posMoved && speedKph >= 8.0)) {
                LIVEMAP_TURN_GAP_MS
            } else {
                LIVEMAP_MIN_GAP_MS
            }
            val mapAge = nowElap - lastLiveMapPushElap
            val needLiveMapPush = forceLiveMap || routeTrackChanged ||
                (mapInputsChanged && mapAge >= minMapGapMs) ||
                mapAge >= LIVEMAP_KEEPALIVE_MS
            if (!lat.isNaN() && !lon.isNaN() && needLiveMapPush) {
                val delta = computeStepDelta(
                    prevLat = dispatchedMapLat,
                    prevLon = dispatchedMapLon,
                    prevSource = dispatchedMapSource,
                    prevElapMs = dispatchedMapElap,
                    lat = lat,
                    lon = lon,
                    source = pose.source,
                    headingDeg = heading,
                    nowElapMs = nowElap
                )
                lastLiveMapPushElap = nowElap
                lastMapLat = lat
                lastMapLon = lon
                lastMapHdg = heading
                lastMapZoom = userZoomX100
                lastMapRadiusM = settings.mapViewRadiusM
                lastMapPpm = effMapPpm
                lastMapLamp = liveLamp
                lastMapRawCount = rawRoads.size
                lastMapRouteCount = activeRouteSegs.size
                val built = LiveMapFrameEncoder.buildFrame(
                    latWgs84 = lat,
                    lonWgs84 = lon,
                    headingDeg = heading,
                    speedKph = zoomSpeedKph,
                    rawRoadsWgs84 = rawRoads,
                    roadsAreGcj02 = roadsAreGcj02,
                    signalStore = signalStore,
                    matchedSignal = sigMatch,
                    liveLampStatus = liveLamp,
                    routeSegmentsWgs84 = activeRouteSegs,
                    zoomScale = userZoomX100 / 100.0,
                    baseCityRadiusM = settings.mapViewRadiusM
                )
                pushedSegs = built.segments.size
                lastPushedRoutePathId = if (navActive) amap.routePathId else 0L
                lastPushedRouteSegs = built.routeSegmentCount
                val pkt = LiveMapFrameEncoder.encodePacket(
                    segments = built.segments,
                    signals = built.signals,
                    speedKph = speedKph.coerceAtLeast(0.0),
                    ppm = built.ppm,
                    headingDeg = heading,
                    zoomX100 = userZoomX100,
                    stepRightDm = delta.stepRightDm,
                    stepFwdDm = delta.stepFwdDm,
                    hasStepDelta = delta.hasStepDelta,
                    samePosRefresh = delta.samePosRefresh
                )
                pendingMapPkt = pkt
                pendingMapLat = lat
                pendingMapLon = lon
                pendingMapSource = pose.source
                pendingMapElap = nowElap
                pendingMapSamePos = delta.samePosRefresh
                bleClient.sendLiveMapPacket(pkt)
                pushRoadBitmap(4, currentRoad, 18f, 168, 22, screenDark, forceBitmaps, nowWall)
            }
        }

        val locStatus = when {
            navActive && amapLocFresh -> "高德导航实时定位"
            !hasLocationPermission() -> "请授予精确定位权限"
            gpsFresh -> String.format(Locale.US, "GPS 实时定位 · 精度 %.0fm", acc)
            fallbackFresh -> String.format(Locale.US, "快速位置就绪 · 精度 %.0fm", acc)
            else -> "正在搜星定位..."
        }
        val navSummary = if (navActive) {
            val nextDistStr = formatDist(amap.nextMeters)
            val remStr = formatDist(amap.remainMeters)
            val actStr = amap.actionLabel.ifBlank { "前方" }
            val nextRd = amap.nextRoad.ifBlank { currentRoad }
            "$nextDistStr 后 $actStr → $nextRd · 剩余 $remStr (预计 ${amap.eta})"
        } else {
            amap.amapStatus
        }

        if (lastConflictCheckElap == 0L || (nowElap - lastConflictCheckElap) >= 15_000L) {
            cachedPortableCastConflict = AmapAidlBridge.isPortableCastEnabled(this)
            lastConflictCheckElap = nowElap
        }
        val (uiLim, uiLimDist, uiLimSrc) = if (navActive) {
            amap.effectiveSpeedLimitDetail(nowElap)
        } else {
            val (cLim, cDist) = amap.effectiveCruiseSpeedLimit(nowElap)
            Triple(cLim, cDist, if (cLim in 1..200) "cruise" else "")
        }

        _state.value = _state.value.copy(
            locationStatus = locStatus,
            latWgs84 = lat,
            lonWgs84 = lon,
            accuracyM = acc,
            speedKph = speedKph,
            headingDeg = heading,
            headingLabel = GeoMath.headingCardinalZh(heading),
            currentRoadName = currentRoad,
            mapStatus = mapStatusText,
            liveSegmentCount = pushedSegs,
            cachedTileCount = openFreeMap.cachedDiskTileCount(),
            osmSignalDistM = sigMatch?.distanceM ?: -1,
            tripDistanceMeters = tripMeters,
            amapConnected = amap.amapConnected,
            amapStatus = amap.amapStatus,
            amapNavActive = navActive,
            amapSummary = navSummary,
            speedLimitKph = uiLim,
            speedLimitDistM = uiLimDist,
            speedLimitSource = uiLimSrc,
            portableCastConflict = cachedPortableCastConflict,
            amapDiagLogs = amapBridge.recentDiagnosticLogs(),
            settings = settings
        )
    }

    private fun pushRoadBitmap(
        areaId: Int,
        text: String,
        sizePx: Float,
        maxW: Int,
        height: Int,
        dark: Boolean,
        force: Boolean,
        nowWall: Long
    ) {
        val clean = text.trim()
        val need = force ||
            lastBmpText[areaId] != clean ||
            lastBmpDark[areaId] != dark ||
            (nowWall - lastBmpAt[areaId] >= BITMAP_RESEND_MS)
        if (!need) return

        val fg = TextBitmapRenderer.rgb565(if (dark) COLOR_WHITE else COLOR_DARK_TEXT)
        val bg = TextBitmapRenderer.rgb565(if (dark) COLOR_BG_DARK else COLOR_BG_LIGHT)
        if (clean.isEmpty() || clean == "-") {
            if (bleClient.sendTextBitmap(areaId, 0, 0, 0, 0, fg, bg, null, clear = true)) {
                lastBmpText[areaId] = clean; lastBmpAt[areaId] = nowWall; lastBmpDark[areaId] = dark
            }
            return
        }
        val bmp = TextBitmapRenderer.render(clean, sizePx, true, maxW, height)
        if (!bmp.isEmpty) {
            if (bleClient.sendTextBitmap(areaId, 0, 0, bmp.width, bmp.height, fg, bg, bmp.mask, clear = false)) {
                lastBmpText[areaId] = clean; lastBmpAt[areaId] = nowWall; lastBmpDark[areaId] = dark
            }
        }
    }

    private fun clearRoadBitmap(areaId: Int) {
        val fg = TextBitmapRenderer.rgb565(COLOR_WHITE)
        val bg = TextBitmapRenderer.rgb565(COLOR_BG_DARK)
        bleClient.sendTextBitmap(areaId, 0, 0, 0, 0, fg, bg, null, clear = true)
        lastBmpText[areaId] = null
        lastBmpAt[areaId] = 0L
    }

    private fun formatDist(m: Long): String = when {
        m < 0L -> "-"
        m >= 1000L -> String.format(Locale.US, "%.1f km", m / 1000.0)
        else -> "${m} 米"
    }

    // ---------- Offline Stores & Location / Sensors ----------

    private fun loadOfflineStores() {
        offlineRoadStore?.close()
        signalStore?.close()
        val dir = File(filesDir, "offline_maps")
        val userRoad = File(dir, "user-roads.alr1")
        offlineRoadStore = if (userRoad.isFile) OfflineRoadMapStore.open(userRoad) else null

        val userSig = File(dir, "user-signals.als1")
        if (userSig.isFile) {
            val s = SignalApproachStore.open(userSig)
            if (s != null) {
                signalStore = s
                _state.value = _state.value.copy(offlineSignalStatus = "全国红绿灯路口库 (${formatRecordCount(s.recordCount)})")
                refreshOfflineRoadSummary()
                return
            }
        }

        // Fast open already-extracted built-in nationwide China+Taiwan signal database
        // Note: Android aapt2 strips `.gz` suffix from assets, storing `livemap/china-signals.als1` deflated in APK.
        val assetEntries = try { assets.list("livemap")?.toSet() ?: emptySet() } catch (_: Exception) { emptySet() }
        val builtinAssetName = when {
            "china-signals.als1" in assetEntries -> "livemap/china-signals.als1"
            "china-signals.als1.gz" in assetEntries -> "livemap/china-signals.als1.gz"
            else -> null
        }
        val builtinFile = File(dir, "builtin-china-signals.als1")
        val stampFile = File(dir, "builtin-china-signals.stamp")
        val appVerCode = try {
            val pi = packageManager.getPackageInfo(packageName, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
        } catch (_: Exception) { 0L }
        val expectedStamp = "v2_${appVerCode}_${builtinAssetName ?: "none"}"

        if (builtinAssetName != null && builtinFile.isFile && stampFile.isFile &&
            (try { stampFile.readText().trim() == expectedStamp } catch (_: Exception) { false })
        ) {
            val s = SignalApproachStore.open(builtinFile)
            if (s != null) {
                signalStore = s
                _state.value = _state.value.copy(offlineSignalStatus = "内置全国红绿灯库 (${formatRecordCount(s.recordCount)})")
                refreshOfflineRoadSummary()
                return
            }
        }

        if (builtinAssetName != null) {
            _state.value = _state.value.copy(offlineSignalStatus = "正在初始化全国红绿灯库...")
            refreshOfflineRoadSummary()
            mapDownloadExec.execute {
                val extracted = extractBuiltinNationwideSignals(dir, builtinAssetName, builtinFile, stampFile, expectedStamp)
                val opened = if (extracted) SignalApproachStore.open(builtinFile) else null
                mainHandler.post {
                    if (opened != null) {
                        signalStore?.close()
                        signalStore = opened
                        _state.value = _state.value.copy(
                            offlineSignalStatus = "内置全国红绿灯库 (${formatRecordCount(opened.recordCount)})"
                        )
                        onServiceTick(forceLiveMap = true, forceBitmaps = false)
                    } else {
                        _state.value = _state.value.copy(offlineSignalStatus = "全国红绿灯库初始化失败")
                    }
                }
            }
            return
        }

        var sigStatus = "未加载路口库"
        signalStore = try {
            assets.open("livemap/dongguan-signals.als1").use { input ->
                SignalApproachStore.fromBytes(input.readBytes())
            }?.also { sigStatus = "内置东莞路口库 (${it.recordCount}条)" }
        } catch (_: Exception) {
            null
        }
        _state.value = _state.value.copy(offlineSignalStatus = sigStatus)
        refreshOfflineRoadSummary()
    }

    private fun extractBuiltinNationwideSignals(
        dir: File,
        assetPath: String,
        target: File,
        stampFile: File,
        expectedStamp: String
    ): Boolean {
        val tmp = File(dir, "builtin-china-signals.als1.tmp")
        return try {
            dir.mkdirs()
            assets.open(assetPath).use { rawIn ->
                val pb = PushbackInputStream(rawIn, 2)
                val hdr = ByteArray(2)
                val nHdr = pb.read(hdr)
                if (nHdr > 0) pb.unread(hdr, 0, nHdr)
                val isGzip = nHdr == 2 && hdr[0] == 0x1F.toByte() && hdr[1] == 0x8B.toByte()
                val src = if (isGzip) GZIPInputStream(pb) else pb
                src.use { input ->
                    FileOutputStream(tmp).use { out ->
                        val buf = ByteArray(32 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                        }
                        out.flush()
                    }
                }
            }
            val check = SignalApproachStore.open(tmp) ?: run { tmp.delete(); return false }
            check.close()
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            stampFile.writeText(expectedStamp)
            true
        } catch (_: Exception) {
            tmp.delete()
            false
        }
    }

    private fun refreshOfflineRoadSummary() {
        val pcmaps = pcmapRepo.listInstalled()
        val roadStatus = when {
            pcmaps.isNotEmpty() -> {
                val totalBytes = pcmaps.sumOf { it.bytes }
                "已下载 ${pcmaps.size} 个省份 (${OfflinePcmapRepository.formatFileSize(totalBytes)})"
            }
            offlineRoadStore != null -> "已导入离线地图 (${offlineRoadStore!!.segmentCount}条路段)"
            else -> "未下载省级离线地图"
        }
        _state.value = _state.value.copy(
            downloadedProvinces = pcmaps,
            offlineRoadStatus = roadStatus
        )
    }

    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    private fun startLocationUpdates() {
        if (locationSubscribed || !hasLocationPermission()) return
        val lm = locationManager ?: return
        try {
            if (lm.allProviders.contains(LocationManager.GPS_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 500L, 0f, gpsListener, Looper.getMainLooper())
            }
            if (lm.allProviders.contains(LocationManager.NETWORK_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 3000L, 5f, gpsListener, Looper.getMainLooper())
            }
            locationSubscribed = true
            seedLastKnownIfNeeded(SystemClock.elapsedRealtime())
        } catch (_: Exception) {}
    }

    private fun stopLocationUpdates() {
        if (!locationSubscribed) return
        try { locationManager?.removeUpdates(gpsListener) } catch (_: Exception) {}
        locationSubscribed = false
    }

    @SuppressLint("MissingPermission")
    private fun seedLastKnownIfNeeded(nowElap: Long) {
        if (!lastGpsLat.isNaN() || !lastFallbackLat.isNaN() || !hasLocationPermission()) return
        val lm = locationManager ?: return
        val providers = listOfNotNull(
            if (Build.VERSION.SDK_INT >= 31) LocationManager.FUSED_PROVIDER else null,
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER
        )
        var best: Location? = null
        for (p in providers) {
            if (!lm.allProviders.contains(p)) continue
            val loc = try { lm.getLastKnownLocation(p) } catch (_: Exception) { null } ?: continue
            if (loc.latitude == 0.0 && loc.longitude == 0.0) continue
            if (best == null || loc.time > best.time) best = loc
        }
        if (best != null) {
            lastFallbackLat = best.latitude
            lastFallbackLon = best.longitude
            lastFallbackAcc = if (best.hasAccuracy()) best.accuracy.toDouble() else 40.0
            lastFallbackElapsedMs = nowElap
        }
    }

    private fun accumulateTrip(lat: Double, lon: Double, acc: Double, nowElap: Long) {
        if (acc > 45.0) return
        if (!lastTripLat.isNaN() && !lastTripLon.isNaN()) {
            val dtSec = ((nowElap - lastTripMs) / 1000.0).coerceAtLeast(0.2)
            val d = GeoMath.haversineMeters(lastTripLat, lastTripLon, lat, lon)
            if (d in 3.0..120.0 * dtSec) {
                tripMeters += d
                prefs.saveTripMeters(tripMeters)
                lastTripLat = lat; lastTripLon = lon; lastTripMs = nowElap
            }
        } else {
            lastTripLat = lat; lastTripLon = lon; lastTripMs = nowElap
        }
    }

    private fun startCompassSensor() {
        val sm = sensorManager ?: return
        val rot = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) ?: return
        try {
            sm.unregisterListener(this)
            sm.registerListener(this, rot, SensorManager.SENSOR_DELAY_UI)
        } catch (_: Exception) {}
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event?.sensor?.type != Sensor.TYPE_ROTATION_VECTOR) return
        SensorManager.getRotationMatrixFromVector(rotMatrix, event.values)
        // Remap when phone is tilted upright (>~63 deg) to avoid 180-deg Euler gimbal-lock flips
        val activeRot = if (kotlin.math.abs(rotMatrix[8]) < 0.45f) {
            SensorManager.remapCoordinateSystem(
                rotMatrix, SensorManager.AXIS_X, SensorManager.AXIS_Z, remappedRotMatrix
            )
            remappedRotMatrix
        } else {
            rotMatrix
        }
        SensorManager.getOrientation(activeRot, orientAngles)
        val rad = orientAngles[0].toDouble()
        if (!rad.isFinite()) return
        val s = kotlin.math.sin(rad)
        val c = kotlin.math.cos(rad)
        if (!hasCompass) {
            compassSin = s
            compassCos = c
            hasCompass = true
        } else {
            compassSin = compassSin * 0.90 + s * 0.10
            compassCos = compassCos * 0.90 + c * 0.10
        }
        val deg = ((Math.toDegrees(kotlin.math.atan2(compassSin, compassCos)) % 360.0) + 360.0) % 360.0
        if (deg.isFinite()) compassDeg = deg
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "圆屏路网后台服务", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun buildNotification(text: String): Notification {
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_roundmap_launcher)
            .setContentTitle("圆屏路网 · 1.75″")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    private fun enterForegroundSafe() {
        val notif = buildNotification(_state.value.bleStatus)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                if (hasLocationPermission()) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                startForeground(NOTIF_ID, notif, types)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        } catch (_: Exception) {
            try { startForeground(NOTIF_ID, notif) } catch (_: Exception) {}
        }
    }

    private fun updateNotification(text: String) {
        try {
            getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, buildNotification(text))
        } catch (_: Exception) {}
    }

    private fun updateWakeLock(hold: Boolean) {
        if (hold) {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RoundMap175:ble")?.apply {
                    setReferenceCounted(false)
                }
            }
            try {
                wakeLock?.acquire(WAKELOCK_LEASE_MS)
                lastWakeLockRenewElap = SystemClock.elapsedRealtime()
            } catch (_: Exception) {}
        } else {
            if (wakeLock?.isHeld == true) {
                try { wakeLock?.release() } catch (_: Exception) {}
            }
            lastWakeLockRenewElap = 0L
        }
    }
}
