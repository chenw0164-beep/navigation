package com.roundmap.link175

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.zip.GZIPInputStream
import javax.net.ssl.HttpsURLConnection
import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sinh
import kotlin.math.tan

data class NamedRoadSegment(
    val lat1: Double,
    val lon1: Double,
    val lat2: Double,
    val lon2: Double,
    val name: String,
    val roadClass: Int
)

data class MvtRoadTile(
    val tileX: Int,
    val tileY: Int,
    val zoom: Int,
    val segments: List<RoadSegment>,
    val namedSegments: List<NamedRoadSegment>
)

data class OpenFreeMapQueryResult(
    val segments: List<RoadSegment>,
    val nearestRoadName: String?,
    val loadedTileCount: Int,
    val totalTileCount: Int
)

/**
 * Pure-Kotlin Mapbox Vector Tile (MVT v2) protobuf decoder for OpenFreeMap / OpenMapTiles
 * `transportation` and `transportation_name` layers (WGS-84 output, zero external dependencies).
 */
object MvtTileDecoder {
    const val DEFAULT_ZOOM = 14
    private const val MAX_FEATURES_PER_LAYER = 16_000

    private val MAJOR_CLASSES = setOf("motorway", "trunk", "primary")
    private val MINOR_CLASSES = setOf(
        "minor", "service", "unclassified", "residential", "track", "living_street"
    )

    fun mapRoadClass(cls: String): Int = when {
        cls in MAJOR_CLASSES -> 3
        cls == "secondary" -> 2
        cls == "tertiary" -> 1
        cls in MINOR_CLASSES -> 0
        else -> -1
    }

    fun lonToTileX(lonDeg: Double, zoom: Int = DEFAULT_ZOOM): Int {
        val n = 1 shl zoom
        val x = floor(((lonDeg + 180.0) / 360.0) * n).toInt()
        return ((x % n) + n) % n
    }

    fun latToTileY(latDeg: Double, zoom: Int = DEFAULT_ZOOM): Int {
        val n = 1 shl zoom
        val clamped = latDeg.coerceIn(-85.05112878, 85.05112878)
        val rad = Math.toRadians(clamped)
        val y = floor((1.0 - ln(tan(rad) + 1.0 / cos(rad)) / PI) / 2.0 * n).toInt()
        return y.coerceIn(0, n - 1)
    }

    fun tilePixelToWgs84(
        tileX: Int,
        tileY: Int,
        zoom: Int,
        extent: Int,
        px: Int,
        py: Int
    ): GeoPoint {
        val n = (1 shl zoom).toDouble()
        val ext = extent.toDouble()
        val lon = ((tileX.toDouble() + px.toDouble() / ext) / n) * 360.0 - 180.0
        val mercY = PI * (1.0 - 2.0 * (tileY.toDouble() + py.toDouble() / ext) / n)
        val lat = Math.toDegrees(atan(sinh(mercY)))
        return GeoPoint(lat, lon)
    }

    fun decode(
        pbfBytes: ByteArray,
        tileX: Int,
        tileY: Int,
        zoom: Int = DEFAULT_ZOOM
    ): MvtRoadTile {
        val segments = ArrayList<RoadSegment>(512)
        val named = ArrayList<NamedRoadSegment>(128)
        val root = ProtoReader(pbfBytes, 0, pbfBytes.size)
        while (root.hasMore()) {
            val tag = root.readVarint32()
            val field = tag ushr 3
            val wire = tag and 7
            if (field == 3 && wire == 2) {
                decodeLayer(root.readSlice(), tileX, tileY, zoom, segments, named)
            } else {
                root.skip(wire)
            }
        }
        return MvtRoadTile(tileX, tileY, zoom, segments, named)
    }

    private fun decodeLayer(
        reader: ProtoReader,
        tileX: Int,
        tileY: Int,
        zoom: Int,
        outSegs: MutableList<RoadSegment>,
        outNamed: MutableList<NamedRoadSegment>
    ) {
        var layerName = ""
        var extent = 4096
        val featureSlices = ArrayList<ProtoReader>(256)
        val keys = ArrayList<String>(32)
        val values = ArrayList<String>(64)

        while (reader.hasMore()) {
            val tag = reader.readVarint32()
            val field = tag ushr 3
            val wire = tag and 7
            when {
                field == 1 && wire == 2 -> layerName = reader.readString()
                field == 2 && wire == 2 -> {
                    if (featureSlices.size < MAX_FEATURES_PER_LAYER) {
                        featureSlices.add(reader.readSlice())
                    } else {
                        reader.skip(wire)
                    }
                }
                field == 3 && wire == 2 -> keys.add(reader.readString())
                field == 4 && wire == 2 -> values.add(readMvtValueAsString(reader.readSlice()))
                field == 5 && wire == 0 -> extent = reader.readVarint32()
                else -> reader.skip(wire)
            }
        }

        val isRoads = layerName == "transportation"
        val isNames = layerName == "transportation_name"
        if (!isRoads && !isNames) return
        if (extent !in 256..16384) return

        val keyClass = keys.indexOf("class")
        val keyNameZh = keys.indexOf("name:zh")
        val keyName = keys.indexOf("name")
        val keyRamp = keys.indexOf("ramp")
        if (isRoads && keyClass < 0) return

        for (feat in featureSlices) {
            var geomType = 0
            var tagsSlice: ProtoReader? = null
            var geomSlice: ProtoReader? = null
            while (feat.hasMore()) {
                val tag = feat.readVarint32()
                val field = tag ushr 3
                val wire = tag and 7
                when {
                    field == 2 && wire == 2 -> tagsSlice = feat.readSlice()
                    field == 3 && wire == 0 -> geomType = feat.readVarint32()
                    field == 4 && wire == 2 -> geomSlice = feat.readSlice()
                    else -> feat.skip(wire)
                }
            }
            if (geomType != 2 || geomSlice == null) continue

            var cls = ""
            var nameZh = ""
            var nameDef = ""
            var isRamp = false
            if (tagsSlice != null) {
                while (tagsSlice.hasMore()) {
                    val kIdx = tagsSlice.readVarint32()
                    if (!tagsSlice.hasMore()) break
                    val vIdx = tagsSlice.readVarint32()
                    val v = if (vIdx in values.indices) values[vIdx] else ""
                    when (kIdx) {
                        keyClass -> cls = v
                        keyNameZh -> nameZh = v
                        keyName -> nameDef = v
                        keyRamp -> isRamp = (v == "1" || v == "yes" || v == "true")
                    }
                }
            }

            val rc = if (keyClass >= 0) mapRoadClass(cls) else 1
            if (isRoads && rc < 0) continue

            val cleanName = sanitizeRoadName(nameZh).ifEmpty { sanitizeRoadName(nameDef) }
            if (!isRoads && cleanName.isEmpty()) continue

            val lines = decodeLineStrings(geomSlice, tileX, tileY, zoom, extent)
            for (line in lines) {
                if (line.size < 2) continue
                for (i in 0 until line.size - 1) {
                    val p1 = line[i]
                    val p2 = line[i + 1]
                    if (p1.lat == p2.lat && p1.lon == p2.lon) continue
                    if (isRoads) {
                        val effectiveClass = if (isRamp && rc > 0) rc - 1 else rc
                        outSegs.add(
                            RoadSegment(
                                lat1 = p1.lat,
                                lon1 = p1.lon,
                                lat2 = p2.lat,
                                lon2 = p2.lon,
                                roadClass = effectiveClass.coerceIn(0, 3),
                                flags = 0
                            )
                        )
                    }
                    if (cleanName.isNotEmpty() && !isRamp) {
                        outNamed.add(
                            NamedRoadSegment(
                                lat1 = p1.lat,
                                lon1 = p1.lon,
                                lat2 = p2.lat,
                                lon2 = p2.lon,
                                name = cleanName,
                                roadClass = rc.coerceIn(0, 3)
                            )
                        )
                    }
                }
            }
        }
    }

    private fun sanitizeRoadName(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > 32) return ""
        for (ch in trimmed) {
            if (ch.isISOControl()) return ""
        }
        return trimmed
    }

    private fun decodeLineStrings(
        geom: ProtoReader,
        tileX: Int,
        tileY: Int,
        zoom: Int,
        extent: Int
    ): List<List<GeoPoint>> {
        val result = ArrayList<List<GeoPoint>>(2)
        var current = ArrayList<GeoPoint>(8)
        var curX = 0
        var curY = 0
        val minBound = -extent
        val maxBound = extent * 2

        while (geom.hasMore()) {
            val cmdInt = geom.readVarint32()
            val cmdId = cmdInt and 0x7
            val count = cmdInt ushr 3
            if (count <= 0 || count > 12_000) break
            when (cmdId) {
                1 -> {
                    for (i in 0 until count) {
                        if (!geom.hasMore()) break
                        curX += geom.readSint32()
                        if (!geom.hasMore()) break
                        curY += geom.readSint32()
                        if (curX < minBound || curX > maxBound || curY < minBound || curY > maxBound) continue
                        if (current.size >= 2) result.add(current)
                        current = ArrayList(8)
                        current.add(tilePixelToWgs84(tileX, tileY, zoom, extent, curX, curY))
                    }
                }
                2 -> {
                    for (i in 0 until count) {
                        if (!geom.hasMore()) break
                        curX += geom.readSint32()
                        if (!geom.hasMore()) break
                        curY += geom.readSint32()
                        if (curX < minBound || curX > maxBound || curY < minBound || curY > maxBound) continue
                        current.add(tilePixelToWgs84(tileX, tileY, zoom, extent, curX, curY))
                    }
                }
                else -> break
            }
        }
        if (current.size >= 2) result.add(current)
        return result
    }

    private fun readMvtValueAsString(r: ProtoReader): String {
        while (r.hasMore()) {
            val tag = r.readVarint32()
            val field = tag ushr 3
            val wire = tag and 7
            when {
                field == 1 && wire == 2 -> return r.readString()
                field == 4 && wire == 0 -> return r.readVarint64().toString()
                field == 5 && wire == 0 -> return r.readVarint64().toString()
                field == 6 && wire == 0 -> return r.readSint32().toString()
                field == 7 && wire == 0 -> return if (r.readVarint32() != 0) "true" else "false"
                else -> r.skip(wire)
            }
        }
        return ""
    }

    fun findNearestRoadName(
        latWgs84: Double,
        lonWgs84: Double,
        namedSegments: List<NamedRoadSegment>,
        maxDistMeters: Double = 80.0
    ): String? {
        if (namedSegments.isEmpty()) return null
        val mPerDegLat = 111_320.0
        val mPerDegLon = 111_320.0 * cos(Math.toRadians(latWgs84))
        var bestName: String? = null
        var bestDist = maxDistMeters
        for (seg in namedSegments) {
            val x1 = (seg.lon1 - lonWgs84) * mPerDegLon
            val y1 = (seg.lat1 - latWgs84) * mPerDegLat
            val x2 = (seg.lon2 - lonWgs84) * mPerDegLon
            val y2 = (seg.lat2 - latWgs84) * mPerDegLat
            val d = pointToSegmentDist(x1, y1, x2, y2)
            if (d < bestDist) {
                bestDist = d
                bestName = seg.name
            }
        }
        return bestName
    }

    private fun pointToSegmentDist(x1: Double, y1: Double, x2: Double, y2: Double): Double {
        val dx = x2 - x1
        val dy = y2 - y1
        val len2 = dx * dx + dy * dy
        if (len2 < 1e-6) return hypot(x1, y1)
        val t = (-(x1 * dx + y1 * dy) / len2).coerceIn(0.0, 1.0)
        return hypot(x1 + t * dx, y1 + t * dy)
    }

    private class ProtoReader(
        private val buf: ByteArray,
        private var pos: Int,
        private val end: Int
    ) {
        fun hasMore(): Boolean = pos < end
        fun readVarint32(): Int = readVarint64().toInt()
        fun readSint32(): Int {
            val raw = readVarint32()
            return (raw ushr 1) xor -(raw and 1)
        }
        fun readVarint64(): Long {
            var shift = 0
            var result = 0L
            while (pos < end && shift < 64) {
                val b = buf[pos++].toInt()
                result = result or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) return result
                shift += 7
            }
            return result
        }
        fun readSlice(): ProtoReader {
            val len = readVarint32().coerceAtLeast(0)
            val start = pos
            val sliceEnd = min(end, start + len)
            pos = sliceEnd
            return ProtoReader(buf, start, sliceEnd)
        }
        fun readString(): String {
            val len = readVarint32().coerceAtLeast(0)
            val start = pos
            val sliceEnd = min(end, start + len)
            pos = sliceEnd
            return String(buf, start, sliceEnd - start, StandardCharsets.UTF_8)
        }
        fun skip(wireType: Int) {
            when (wireType) {
                0 -> readVarint64()
                1 -> pos = min(end, pos + 8)
                2 -> {
                    val len = readVarint32().coerceAtLeast(0)
                    pos = min(end, pos + len)
                }
                5 -> pos = min(end, pos + 4)
                else -> pos = end
            }
        }
    }
}

/**
 * Automatic OpenFreeMap zoom-14 vector tile client with in-memory LRU + persistent disk cache.
 */
class OpenFreeMapTileStore(
    private val cacheDir: File?,
    private val onTileLoaded: (() -> Unit)? = null,
    private val offlinePcmapLookup: ((tileX: Int, tileY: Int) -> ByteArray?)? = null
) : Closeable {

    data class TileKey(val x: Int, val y: Int, val zoom: Int = MvtTileDecoder.DEFAULT_ZOOM)

    companion object {
        private const val TILEJSON_URL = "https://tiles.openfreemap.org/backup_planet"
        private const val USER_AGENT = "RoundMap175/1.0.0"
        private const val MAX_TILEJSON_BYTES = 256 * 1024
        private const val MAX_TILE_BYTES = 2 * 1024 * 1024
        private const val MAX_RAM_TILES = 32
        private const val MAX_DISK_TILES = 160
        private const val FAIL_BACKOFF_MS = 12_000L
        private const val TEMPLATE_TTL_MS = 24L * 3600_000L
    }

    private val lock = Any()
    private val ramCache = object : LinkedHashMap<TileKey, MvtRoadTile>(MAX_RAM_TILES + 4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<TileKey, MvtRoadTile>?): Boolean =
            size > MAX_RAM_TILES
    }
    private val inFlight = ConcurrentHashMap.newKeySet<TileKey>()
    private val failedAtMs = ConcurrentHashMap<TileKey, Long>()
    private val executor: ExecutorService = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "OpenFreeMapTile").apply { isDaemon = true }
    }

    @Volatile private var tileTemplate: String? = null
    @Volatile private var templateLoadedAtMs: Long = 0L
    @Volatile private var lastTemplateFailMs: Long = 0L
    @Volatile private var closed = false
    @Volatile var lastStatus: String = "等待定位"
        private set

    init {
        cacheDir?.mkdirs()
        loadCachedTemplate()
    }

    fun cachedDiskTileCount(): Int =
        cacheDir?.listFiles { f -> f.isFile && f.name.endsWith(".pbf") }?.size ?: 0

    fun clearCache() {
        synchronized(lock) { ramCache.clear() }
        failedAtMs.clear()
        cacheDir?.listFiles { f -> f.isFile && f.name.endsWith(".pbf") }?.forEach { it.delete() }
    }

    fun invalidateRamCache() {
        synchronized(lock) { ramCache.clear() }
    }

    fun tilesForArea(
        latWgs84: Double,
        lonWgs84: Double,
        radiusMeters: Double = 480.0,
        headingDeg: Double? = null
    ): List<TileKey> {
        val zoom = MvtTileDecoder.DEFAULT_ZOOM
        val n = 1 shl zoom
        val out = LinkedHashSet<TileKey>(6)
        val dLat = radiusMeters / 111_195.0
        val cosLat = cos(Math.toRadians(latWgs84.coerceIn(-85.0, 85.0))).coerceAtLeast(0.05)
        val dLon = dLat / cosLat
        val xMin = MvtTileDecoder.lonToTileX(lonWgs84 - dLon, zoom)
        val xMax = MvtTileDecoder.lonToTileX(lonWgs84 + dLon, zoom)
        val yMin = MvtTileDecoder.latToTileY(latWgs84 + dLat, zoom)
        val yMax = MvtTileDecoder.latToTileY(latWgs84 - dLat, zoom)
        // Center tile first so it fetches immediately
        out.add(TileKey(MvtTileDecoder.lonToTileX(lonWgs84, zoom), MvtTileDecoder.latToTileY(latWgs84, zoom), zoom))
        val xSpan = ((xMax - xMin + n) % n).coerceAtMost(2)
        for (dx in 0..xSpan) {
            val tx = (xMin + dx) % n
            for (ty in min(yMin, yMax)..max(yMin, yMax)) {
                out.add(TileKey(tx, ty, zoom))
            }
        }
        if (headingDeg != null && headingDeg.isFinite()) {
            val rad = Math.toRadians(headingDeg)
            val aLat = latWgs84 + cos(rad) * 520.0 / 111_195.0
            val aLon = lonWgs84 + sin(rad) * 520.0 / (111_195.0 * cosLat)
            out.add(TileKey(MvtTileDecoder.lonToTileX(aLon, zoom), MvtTileDecoder.latToTileY(aLat, zoom), zoom))
        }
        return out.toList()
    }

    fun queryNearby(
        latWgs84: Double,
        lonWgs84: Double,
        radiusMeters: Double = 480.0,
        headingDeg: Double? = null,
        allowNetwork: Boolean = true,
        preferOfflinePcmap: Boolean = false,
        allowOfflinePcmap: Boolean = true
    ): OpenFreeMapQueryResult {
        if (closed || !latWgs84.isFinite() || !lonWgs84.isFinite()) {
            return OpenFreeMapQueryResult(emptyList(), null, 0, 0)
        }
        val keys = tilesForArea(latWgs84, lonWgs84, radiusMeters, headingDeg)
        val segs = ArrayList<RoadSegment>(512)
        val named = ArrayList<NamedRoadSegment>(128)
        var loaded = 0
        var pcmapHits = 0
        val now = System.currentTimeMillis()

        for (key in keys) {
            var tile = synchronized(lock) { ramCache[key] }
            if (tile == null && allowOfflinePcmap && preferOfflinePcmap) {
                tile = loadFromPcmap(key)
                if (tile != null) {
                    pcmapHits++
                    synchronized(lock) { ramCache[key] = tile }
                }
            }
            if (tile == null) {
                tile = loadFromDisk(key)
                if (tile != null) {
                    synchronized(lock) { ramCache[key] = tile }
                }
            }
            if (tile == null && allowOfflinePcmap && !preferOfflinePcmap) {
                tile = loadFromPcmap(key)
                if (tile != null) {
                    pcmapHits++
                    synchronized(lock) { ramCache[key] = tile }
                }
            }
            if (tile != null) {
                loaded++
                segs.addAll(tile.segments)
                named.addAll(tile.namedSegments)
            } else if (allowNetwork) {
                val failAt = failedAtMs[key] ?: 0L
                if (now - failAt >= FAIL_BACKOFF_MS) {
                    scheduleFetch(key)
                }
            }
        }

        val nearestName = MvtTileDecoder.findNearestRoadName(latWgs84, lonWgs84, named)
        val offlineActive = preferOfflinePcmap && (pcmapHits > 0 || !allowNetwork)
        lastStatus = when {
            loaded > 0 && offlineActive && nearestName != null -> "离线地图 · $nearestName"
            loaded > 0 && offlineActive -> "离线地图已就绪 ($loaded/${keys.size}块)"
            loaded > 0 && nearestName != null -> "在线路网 · $nearestName"
            loaded > 0 -> "在线路网已就绪 ($loaded/${keys.size}块)"
            inFlight.isNotEmpty() -> "正在拉取在线瓦片..."
            !allowNetwork -> "仅离线模式（未下载该省离线包）"
            else -> "在线瓦片待联网"
        }
        return OpenFreeMapQueryResult(segs, nearestName, loaded, keys.size)
    }

    private fun loadFromPcmap(key: TileKey): MvtRoadTile? {
        val lookup = offlinePcmapLookup ?: return null
        return try {
            val raw = lookup(key.x, key.y) ?: return null
            MvtTileDecoder.decode(maybeGunzip(raw), key.x, key.y, key.zoom)
        } catch (_: Exception) {
            null
        }
    }

    private fun scheduleFetch(key: TileKey) {
        if (closed) return
        if (!inFlight.add(key)) return
        try {
            executor.execute {
                try {
                    fetchTile(key)
                } finally {
                    inFlight.remove(key)
                }
            }
        } catch (_: Exception) {
            inFlight.remove(key)
        }
    }

    private fun fetchTile(key: TileKey) {
        val tmpl = ensureTemplate() ?: run {
            failedAtMs[key] = System.currentTimeMillis()
            return
        }
        val url = tmpl
            .replace("{z}", key.zoom.toString())
            .replace("{x}", key.x.toString())
            .replace("{y}", key.y.toString())
        try {
            val raw = httpGetBytes(url, MAX_TILE_BYTES)
            val pbf = maybeGunzip(raw)
            val tile = MvtTileDecoder.decode(pbf, key.x, key.y, key.zoom)
            synchronized(lock) { ramCache[key] = tile }
            saveToDisk(key, pbf)
            failedAtMs.remove(key)
            onTileLoaded?.invoke()
        } catch (_: Exception) {
            failedAtMs[key] = System.currentTimeMillis()
        }
    }

    private fun ensureTemplate(): String? {
        val now = System.currentTimeMillis()
        val cur = tileTemplate
        if (cur != null && now - templateLoadedAtMs < TEMPLATE_TTL_MS) return cur
        if (now - lastTemplateFailMs < FAIL_BACKOFF_MS && cur != null) return cur
        return try {
            val raw = maybeGunzip(httpGetBytes(TILEJSON_URL, MAX_TILEJSON_BYTES))
            val json = JSONObject(String(raw, StandardCharsets.UTF_8))
            val tmpl = json.getJSONArray("tiles").getString(0)
            if (!tmpl.startsWith("https://tiles.openfreemap.org/") || !tmpl.endsWith("/{z}/{x}/{y}.pbf")) {
                throw IllegalStateException("Unexpected tile template")
            }
            tileTemplate = tmpl
            templateLoadedAtMs = now
            saveCachedTemplate(tmpl)
            tmpl
        } catch (_: Exception) {
            lastTemplateFailMs = now
            cur
        }
    }

    private fun httpGetBytes(urlStr: String, maxBytes: Int): ByteArray {
        val conn = (URL(urlStr).openConnection() as HttpsURLConnection)
        try {
            conn.instanceFollowRedirects = true
            conn.useCaches = false
            conn.connectTimeout = 5000
            conn.readTimeout = 5000
            conn.setRequestProperty("User-Agent", USER_AGENT)
            conn.setRequestProperty("Accept-Encoding", "gzip")
            val code = conn.responseCode
            if (code != 200) throw IllegalStateException("HTTP $code")
            val enc = conn.contentEncoding
            conn.inputStream.use { rawIn ->
                val stream: InputStream = if (enc != null && enc.equals("gzip", ignoreCase = true)) {
                    GZIPInputStream(rawIn)
                } else rawIn
                val out = ByteArrayOutputStream(8192)
                val buf = ByteArray(8192)
                while (true) {
                    val n = stream.read(buf)
                    if (n < 0) break
                    if (out.size() + n > maxBytes) throw IllegalStateException("Limit exceeded")
                    out.write(buf, 0, n)
                }
                return out.toByteArray()
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun maybeGunzip(bytes: ByteArray): ByteArray {
        if (bytes.size >= 2 && bytes[0] == 0x1F.toByte() && bytes[1] == 0x8B.toByte()) {
            GZIPInputStream(bytes.inputStream()).use { gzip ->
                val out = ByteArrayOutputStream(bytes.size * 2)
                val buf = ByteArray(8192)
                while (true) {
                    val n = gzip.read(buf)
                    if (n < 0) break
                    if (out.size() + n > MAX_TILE_BYTES) throw IllegalStateException("Tile too large")
                    out.write(buf, 0, n)
                }
                return out.toByteArray()
            }
        }
        return bytes
    }

    private fun tileFile(key: TileKey): File? = cacheDir?.let { File(it, "${key.zoom}_${key.x}_${key.y}.pbf") }

    private fun loadFromDisk(key: TileKey): MvtRoadTile? {
        val f = tileFile(key) ?: return null
        if (!f.isFile || f.length() !in 16..MAX_TILE_BYTES) return null
        return try {
            val bytes = maybeGunzip(f.readBytes())
            f.setLastModified(System.currentTimeMillis())
            MvtTileDecoder.decode(bytes, key.x, key.y, key.zoom)
        } catch (_: Exception) {
            null
        }
    }

    private fun saveToDisk(key: TileKey, pbf: ByteArray) {
        val dir = cacheDir ?: return
        val target = tileFile(key) ?: return
        try {
            dir.mkdirs()
            val tmp = File(dir, "${target.name}.tmp")
            tmp.writeBytes(pbf)
            if (target.exists()) target.delete()
            tmp.renameTo(target)
            val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".pbf") } ?: return
            if (files.size > MAX_DISK_TILES) {
                files.sortBy { it.lastModified() }
                for (i in 0 until files.size - MAX_DISK_TILES) files[i].delete()
            }
        } catch (_: Exception) {}
    }

    private fun loadCachedTemplate() {
        val f = cacheDir?.let { File(it, "tilejson_template.txt") } ?: return
        if (!f.isFile) return
        try {
            val txt = f.readText(StandardCharsets.UTF_8).trim()
            if (txt.startsWith("https://tiles.openfreemap.org/") && txt.endsWith("/{z}/{x}/{y}.pbf")) {
                tileTemplate = txt
                templateLoadedAtMs = f.lastModified()
            }
        } catch (_: Exception) {}
    }

    private fun saveCachedTemplate(tmpl: String) {
        val f = cacheDir?.let { File(it, "tilejson_template.txt") } ?: return
        try {
            cacheDir.mkdirs()
            f.writeText(tmpl, StandardCharsets.UTF_8)
        } catch (_: Exception) {}
    }

    override fun close() {
        closed = true
        executor.shutdownNow()
    }
}
