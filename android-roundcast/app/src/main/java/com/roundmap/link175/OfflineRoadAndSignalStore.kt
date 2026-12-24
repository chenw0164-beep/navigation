package com.roundmap.link175

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

data class RoadSegment(
    val lat1: Double,
    val lon1: Double,
    val lat2: Double,
    val lon2: Double,
    val roadClass: Int,
    val flags: Int
)

data class SignalApproachRecord(
    val signalId: Long,
    val signalLat: Double,
    val signalLon: Double,
    val sampleLat: Double,
    val sampleLon: Double,
    val headingDeg: Double,
    val distM: Int,
    val roadClass: Int
)

data class SignalMatch(
    val signalId: Long,
    val distanceM: Int,
    val signalLat: Double,
    val signalLon: Double,
    val roadClass: Int,
    val remainingTtlMs: Long
)

data class LiveMapScreenSegment(
    val sx1: Int,
    val sy1: Int,
    val sx2: Int,
    val sy2: Int,
    val roadClass: Int
)

data class LiveMapScreenSignal(
    val sx: Int,
    val sy: Int,
    val statusCode: Int
)

data class LiveMapBuiltFrame(
    val segments: List<LiveMapScreenSegment>,
    val signals: List<LiveMapScreenSignal>,
    val ppm: Double
) {
    val routeSegmentCount: Int
        get() = segments.count { it.roadClass >= LiveMapFrameEncoder.ROAD_CLASS_ROUTE_CLEAR }
}

/**
 * Spatial-grid reader for offline ALR1 vector road packs (WGS-84 or GCJ-02).
 */
class OfflineRoadMapStore private constructor(
    val cellSizeE5: Int,
    val cellCount: Int,
    val segmentCount: Int,
    val isGcj02: Boolean,
    private val cellKeys: LongArray,
    private val cellOffsets: IntArray,
    private val cellCounts: IntArray,
    private val recordsStartOffset: Long,
    private val memoryBytes: ByteArray?,
    private val raf: RandomAccessFile?
) : Closeable {

    companion object {
        private const val HEADER_BYTES = 24
        private const val INDEX_ENTRY_BYTES = 16
        private const val SEG_BYTES = 10

        fun open(file: File): OfflineRoadMapStore? {
            if (!file.isFile || file.length() < HEADER_BYTES) return null
            val raf = try { RandomAccessFile(file, "r") } catch (_: Exception) { return null }
            return try {
                val hdr = ByteArray(HEADER_BYTES)
                raf.readFully(hdr)
                val p = parseHeader(hdr, file.length()) ?: run { raf.close(); return null }
                val idx = ByteArray(p.cellCount * INDEX_ENTRY_BYTES)
                raf.readFully(idx)
                val (k, o, c) = parseIndex(idx, p.cellCount, file.length() - p.recordsStart)
                    ?: run { raf.close(); return null }
                OfflineRoadMapStore(p.cellSizeE5, p.cellCount, p.segmentCount, p.isGcj02, k, o, c, p.recordsStart, null, raf)
            } catch (_: Exception) {
                try { raf.close() } catch (_: Exception) {}
                null
            }
        }

        private data class ParsedHeader(
            val cellSizeE5: Int,
            val cellCount: Int,
            val segmentCount: Int,
            val isGcj02: Boolean,
            val recordsStart: Long
        )

        private fun parseHeader(bytes: ByteArray, totalSize: Long): ParsedHeader? {
            if (bytes.size < HEADER_BYTES) return null
            if (bytes[0] != 'A'.code.toByte() || bytes[1] != 'L'.code.toByte() ||
                bytes[2] != 'R'.code.toByte() || bytes[3] != '1'.code.toByte()
            ) return null
            val bb = ByteBuffer.wrap(bytes, 4, HEADER_BYTES - 4).order(ByteOrder.LITTLE_ENDIAN)
            val version = bb.short.toInt() and 0xFFFF
            val flags = bb.short.toInt() and 0xFFFF
            val cellSizeE5 = bb.int
            val cellCount = bb.int
            val segmentCount = bb.int
            if (version != 1 || cellSizeE5 < 100 || cellCount < 0 || segmentCount < 0) return null
            val recordsStart = HEADER_BYTES.toLong() + cellCount.toLong() * INDEX_ENTRY_BYTES.toLong()
            if (recordsStart > totalSize || cellCount > 2_000_000) return null
            return ParsedHeader(cellSizeE5, cellCount, segmentCount, (flags and 1) != 0, recordsStart)
        }

        private fun parseIndex(indexBytes: ByteArray, cellCount: Int, recordsLength: Long): Triple<LongArray, IntArray, IntArray>? {
            val keys = LongArray(cellCount)
            val offs = IntArray(cellCount)
            val cnts = IntArray(cellCount)
            val bb = ByteBuffer.wrap(indexBytes).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until cellCount) {
                val k = bb.long
                val o = bb.int
                val c = bb.int
                if (o < 0 || c <= 0 || o.toLong() + c.toLong() * SEG_BYTES.toLong() > recordsLength) return null
                if (i > 0 && k < keys[i - 1]) return null
                keys[i] = k; offs[i] = o; cnts[i] = c
            }
            return Triple(keys, offs, cnts)
        }
    }

    @Synchronized
    fun queryNearbyWgs84(latWgs84: Double, lonWgs84: Double): List<RoadSegment> {
        if (cellCount == 0) return emptyList()
        val queryPt = if (isGcj02) GeoMath.wgs84ToGcj02(latWgs84, lonWgs84) else GeoPoint(latWgs84, lonWgs84)
        val latE5 = (queryPt.lat * 1e5).roundToInt()
        val lonE5 = (queryPt.lon * 1e5).roundToInt()
        val cLat = GeoMath.cellCoord(latE5, cellSizeE5)
        val cLon = GeoMath.cellCoord(lonE5, cellSizeE5)
        val out = ArrayList<RoadSegment>(256)
        for (dl in -1..1) {
            for (dr in -1..1) {
                val lc = cLat + dl
                val rc = cLon + dr
                val idx = findCell(GeoMath.cellKey(lc, rc))
                if (idx >= 0) readCell(idx, lc, rc, out)
            }
        }
        return out
    }

    private fun findCell(key: Long): Int {
        var lo = 0; var hi = cellCount - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val v = cellKeys[mid]
            when {
                v < key -> lo = mid + 1
                v > key -> hi = mid - 1
                else -> return mid
            }
        }
        return -1
    }

    private fun readCell(cellIndex: Int, latCell: Int, lonCell: Int, out: MutableList<RoadSegment>) {
        val count = cellCounts[cellIndex]
        val byteLen = count * SEG_BYTES
        val buf = ByteArray(byteLen)
        val start = recordsStartOffset + cellOffsets[cellIndex].toLong()
        if (memoryBytes != null) {
            val s = start.toInt()
            if (s < 0 || s + byteLen > memoryBytes.size) return
            System.arraycopy(memoryBytes, s, buf, 0, byteLen)
        } else {
            val f = raf ?: return
            try { f.seek(start); f.readFully(buf) } catch (_: Exception) { return }
        }
        val origLatE5 = latCell * cellSizeE5
        val origLonE5 = lonCell * cellSizeE5
        val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until count) {
            val d1a = bb.short.toInt()
            val d1o = bb.short.toInt()
            val d2a = bb.short.toInt()
            val d2o = bb.short.toInt()
            val rc = bb.get().toInt() and 0xFF
            val fl = bb.get().toInt() and 0xFF
            out += RoadSegment(
                (origLatE5 + d1a) / 1e5, (origLonE5 + d1o) / 1e5,
                (origLatE5 + d2a) / 1e5, (origLonE5 + d2o) / 1e5,
                rc, fl
            )
        }
    }

    @Synchronized
    override fun close() {
        try { raf?.close() } catch (_: Exception) {}
    }
}

/**
 * Spatial-grid reader for offline ALS1 OSM traffic-signal approach indices (WGS-84).
 */
class SignalApproachStore private constructor(
    val version: Int,
    val cellSizeE5: Int,
    val cellCount: Int,
    val recordCount: Int,
    private val cellKeys: LongArray,
    private val cellOffsets: IntArray,
    private val cellCounts: IntArray,
    private val recordsStartOffset: Long,
    private val memoryBytes: ByteArray?,
    private val raf: RandomAccessFile?
) : Closeable {

    companion object {
        private const val HEADER_BYTES = 24
        private const val INDEX_ENTRY_BYTES = 16
        private const val RECORD_BYTES_V1 = 24
        private const val RECORD_BYTES_V2 = 12

        fun open(file: File): SignalApproachStore? {
            if (!file.isFile || file.length() < HEADER_BYTES) return null
            val raf = try { RandomAccessFile(file, "r") } catch (_: Exception) { return null }
            return try {
                val hdr = ByteArray(HEADER_BYTES)
                raf.readFully(hdr)
                val p = parseHeader(hdr, file.length()) ?: run { raf.close(); return null }
                val idx = ByteArray(p.cellCount * INDEX_ENTRY_BYTES)
                raf.readFully(idx)
                val (k, o, c) = parseIndex(idx, p.cellCount, p.recordBytes, file.length() - p.recordsStart)
                    ?: run { raf.close(); return null }
                SignalApproachStore(p.version, p.cellSizeE5, p.cellCount, p.recordCount, k, o, c, p.recordsStart, null, raf)
            } catch (_: Exception) {
                try { raf.close() } catch (_: Exception) {}
                null
            }
        }

        fun fromBytes(bytes: ByteArray): SignalApproachStore? {
            if (bytes.size < HEADER_BYTES) return null
            val p = parseHeader(bytes, bytes.size.toLong()) ?: return null
            val idxEnd = HEADER_BYTES + p.cellCount * INDEX_ENTRY_BYTES
            if (idxEnd > bytes.size) return null
            val (k, o, c) = parseIndex(
                bytes.copyOfRange(HEADER_BYTES, idxEnd),
                p.cellCount,
                p.recordBytes,
                bytes.size.toLong() - p.recordsStart
            ) ?: return null
            return SignalApproachStore(p.version, p.cellSizeE5, p.cellCount, p.recordCount, k, o, c, p.recordsStart, bytes, null)
        }

        private data class ParsedHeader(
            val version: Int,
            val recordBytes: Int,
            val cellSizeE5: Int,
            val cellCount: Int,
            val recordCount: Int,
            val recordsStart: Long
        )

        private fun parseHeader(bytes: ByteArray, totalSize: Long): ParsedHeader? {
            if (bytes.size < HEADER_BYTES) return null
            if (bytes[0] != 'A'.code.toByte() || bytes[1] != 'L'.code.toByte() ||
                bytes[2] != 'S'.code.toByte() || bytes[3] != '1'.code.toByte()
            ) return null
            val bb = ByteBuffer.wrap(bytes, 4, HEADER_BYTES - 4).order(ByteOrder.LITTLE_ENDIAN)
            val version = bb.short.toInt() and 0xFFFF
            bb.short // flags
            val cellSizeE5 = bb.int
            val cellCount = bb.int
            val recordCount = bb.int
            val recBytes = when (version) {
                1 -> RECORD_BYTES_V1
                2 -> RECORD_BYTES_V2
                else -> return null
            }
            if (cellSizeE5 < 100 || cellCount < 0 || recordCount < 0) return null
            val recordsStart = HEADER_BYTES.toLong() + cellCount.toLong() * INDEX_ENTRY_BYTES.toLong()
            if (recordsStart > totalSize || cellCount > 2_000_000) return null
            return ParsedHeader(version, recBytes, cellSizeE5, cellCount, recordCount, recordsStart)
        }

        private fun parseIndex(
            indexBytes: ByteArray,
            cellCount: Int,
            recordBytes: Int,
            recordsLength: Long
        ): Triple<LongArray, IntArray, IntArray>? {
            val keys = LongArray(cellCount)
            val offs = IntArray(cellCount)
            val cnts = IntArray(cellCount)
            val bb = ByteBuffer.wrap(indexBytes).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until cellCount) {
                val k = bb.long
                val o = bb.int
                val c = bb.int
                if (o < 0 || c <= 0 || o.toLong() + c.toLong() * recordBytes.toLong() > recordsLength) return null
                if (i > 0 && k < keys[i - 1]) return null
                keys[i] = k; offs[i] = o; cnts[i] = c
            }
            return Triple(keys, offs, cnts)
        }
    }

    @Synchronized
    fun queryNearby(latWgs84: Double, lonWgs84: Double): List<SignalApproachRecord> {
        if (cellCount == 0) return emptyList()
        val latE5 = (latWgs84 * 1e5).roundToInt()
        val lonE5 = (lonWgs84 * 1e5).roundToInt()
        val cLat = GeoMath.cellCoord(latE5, cellSizeE5)
        val cLon = GeoMath.cellCoord(lonE5, cellSizeE5)
        val out = ArrayList<SignalApproachRecord>(64)
        for (dl in -1..1) {
            for (dr in -1..1) {
                val lc = cLat + dl
                val rc = cLon + dr
                val idx = findCell(GeoMath.cellKey(lc, rc))
                if (idx >= 0) readCell(idx, lc, rc, out)
            }
        }
        return out
    }

    private fun findCell(key: Long): Int {
        var lo = 0; var hi = cellCount - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val v = cellKeys[mid]
            when {
                v < key -> lo = mid + 1
                v > key -> hi = mid - 1
                else -> return mid
            }
        }
        return -1
    }

    private fun readCell(cellIndex: Int, latCell: Int, lonCell: Int, out: MutableList<SignalApproachRecord>) {
        val count = cellCounts[cellIndex]
        val recBytes = if (version == 2) RECORD_BYTES_V2 else RECORD_BYTES_V1
        val byteLen = count * recBytes
        val buf = ByteArray(byteLen)
        val start = recordsStartOffset + cellOffsets[cellIndex].toLong()
        if (memoryBytes != null) {
            val s = start.toInt()
            if (s < 0 || s + byteLen > memoryBytes.size) return
            System.arraycopy(memoryBytes, s, buf, 0, byteLen)
        } else {
            val f = raf ?: return
            try { f.seek(start); f.readFully(buf) } catch (_: Exception) { return }
        }
        val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
        if (version == 2) {
            val origLatE5 = latCell * cellSizeE5
            val origLonE5 = lonCell * cellSizeE5
            for (i in 0 until count) {
                val sLatE5 = origLatE5 + bb.short.toInt()
                val sLonE5 = origLonE5 + bb.short.toInt()
                val aLatE5 = origLatE5 + bb.short.toInt()
                val aLonE5 = origLonE5 + bb.short.toInt()
                val hdg = (bb.short.toInt() and 0xFFFF) / 10.0
                val distAndCls = bb.short.toInt() and 0xFFFF
                val distM = distAndCls and 0x0FFF
                val rc = (distAndCls ushr 12) and 0x03
                val sid = (sLatE5.toLong() shl 32) xor (sLonE5.toLong() and 0xFFFF_FFFFL)
                out += SignalApproachRecord(
                    sid, sLatE5 / 1e5, sLonE5 / 1e5,
                    aLatE5 / 1e5, aLonE5 / 1e5, hdg, distM, rc
                )
            }
        } else {
            for (i in 0 until count) {
                val sLatE5 = bb.int
                val sLonE5 = bb.int
                val aLatE5 = bb.int
                val aLonE5 = bb.int
                val hdg = (bb.short.toInt() and 0xFFFF) / 10.0
                val distM = bb.short.toInt() and 0xFFFF
                val rc = bb.get().toInt() and 0xFF
                bb.get(); bb.short
                val sid = (sLatE5.toLong() shl 32) xor (sLonE5.toLong() and 0xFFFF_FFFFL)
                out += SignalApproachRecord(
                    sid, sLatE5 / 1e5, sLonE5 / 1e5,
                    aLatE5 / 1e5, aLonE5 / 1e5, hdg, distM, rc
                )
            }
        }
    }

    @Synchronized
    override fun close() {
        try { raf?.close() } catch (_: Exception) {}
    }
}

class SignalApproachMatcher {
    companion object {
        const val TTL_MS = 4_000L
        const val MAX_DISTANCE_M = 450
        const val MAX_ACCURACY_M = 40.0
        const val MIN_SPEED_MPS = 1.5
        const val MAX_HEADING_DIFF_DEG = 45.0
        const val MAX_CROSS_TRACK_M = 16.0
        const val MAX_ALONG_STEP_M = 32.0
    }

    private var activeId: Long = 0L
    private var activeDistM: Int = -1
    private var activeLat: Double = 0.0
    private var activeLon: Double = 0.0
    private var activeRoadClass: Int = 0
    private var activeAtMs: Long = -1L

    @Synchronized
    fun update(
        store: SignalApproachStore?,
        lat: Double,
        lon: Double,
        headingDeg: Double?,
        speedMps: Double?,
        accuracyM: Double?,
        nowMs: Long
    ): SignalMatch? {
        if (store == null || !lat.isFinite() || !lon.isFinite()) return current(nowMs)
        if (accuracyM != null && accuracyM > MAX_ACCURACY_M) return current(nowMs)
        if (speedMps != null && speedMps < MIN_SPEED_MPS) return current(nowMs)
        val hdg = headingDeg ?: return current(nowMs)

        val candidates = store.queryNearby(lat, lon)
        var best: SignalApproachRecord? = null
        var bestDistM = Int.MAX_VALUE
        var bestScore = Double.POSITIVE_INFINITY

        for (rec in candidates) {
            if (rec.distM > MAX_DISTANCE_M) continue
            val hDiff = GeoMath.headingDeltaDeg(hdg, rec.headingDeg)
            if (hDiff > MAX_HEADING_DIFF_DEG) continue
            val mPerLat = 111_320.0
            val mPerLon = 111_320.0 * cos(Math.toRadians(rec.sampleLat))
            val dx = (lon - rec.sampleLon) * mPerLon
            val dy = (lat - rec.sampleLat) * mPerLat
            val rad = Math.toRadians(rec.headingDeg)
            val ux = sin(rad); val uy = cos(rad)
            val along = dx * ux + dy * uy
            val cross = kotlin.math.abs(dx * uy - dy * ux)
            if (cross > MAX_CROSS_TRACK_M || along < -MAX_ALONG_STEP_M || along > MAX_ALONG_STEP_M) continue
            val estDist = (rec.distM - along).roundToInt().coerceIn(0, MAX_DISTANCE_M)
            val stickyBonus = if (rec.signalId == activeId && activeAtMs > 0 && nowMs - activeAtMs < TTL_MS) -20.0 else 0.0
            val score = estDist + cross * 2.5 + hDiff * 0.6 + stickyBonus
            if (score < bestScore) {
                bestScore = score
                best = rec
                bestDistM = estDist
            }
        }

        if (best != null) {
            activeId = best.signalId
            activeDistM = bestDistM
            activeLat = best.signalLat
            activeLon = best.signalLon
            activeRoadClass = best.roadClass
            activeAtMs = nowMs
            return SignalMatch(activeId, activeDistM, activeLat, activeLon, activeRoadClass, TTL_MS)
        }
        return current(nowMs)
    }

    @Synchronized
    fun current(nowMs: Long): SignalMatch? {
        if (activeAtMs < 0L || activeDistM < 0) return null
        val age = nowMs - activeAtMs
        if (age < 0L || age >= TTL_MS) {
            activeAtMs = -1L; activeDistM = -1
            return null
        }
        return SignalMatch(activeId, activeDistM, activeLat, activeLon, activeRoadClass, TTL_MS - age)
    }

    @Synchronized
    fun clear() {
        activeId = 0L; activeDistM = -1; activeAtMs = -1L
    }
}

/**
 * Projects live roads (OpenFreeMap MVT or offline ALR1) + OSM traffic signals into heading-up
 * 360x360 logical round-screen coordinates and encodes single-write FFE2 "NB" v2 type=2 packets (<= 504 B).
 */
object LiveMapFrameEncoder {
    const val PACKET_TYPE_LIVEMAP = 2
    const val SCREEN_SIZE = 360
    const val CENTER = 180
    const val VISIBLE_RADIUS_PX = 176.1
    const val CLIP_RADIUS = 186
    const val MAX_SEGMENTS = 52
    const val MAX_ROUTE_SEGMENTS = 26
    const val MAX_SIGNALS = 4
    const val ROAD_CLASS_ROUTE_CLEAR = 4
    const val ROAD_CLASS_ROUTE_SLOW = 5
    const val ROAD_CLASS_ROUTE_JAM = 6
    private const val HEADER_BYTES = 24
    private const val SEG_WIRE_BYTES = 9
    private const val SIG_WIRE_BYTES = 5

    fun pixelsPerMeter(speedKph: Double, baseCityRadiusM: Int = 245): Double {
        val clampedRadius = baseCityRadiusM.coerceIn(80, 360)
        val cityPpm = if (clampedRadius == 245) 0.72 else (VISIBLE_RADIUS_PX / clampedRadius.toDouble())
        val highwayPpm = (cityPpm * (0.42 / 0.72)).coerceAtLeast(0.28)
        return when {
            speedKph <= 50.0 -> cityPpm
            speedKph >= 120.0 -> highwayPpm
            else -> cityPpm - ((speedKph - 50.0) / 70.0) * (cityPpm - highwayPpm)
        }
    }

    fun buildFrame(
        latWgs84: Double,
        lonWgs84: Double,
        headingDeg: Double,
        speedKph: Double,
        rawRoadsWgs84: List<RoadSegment>,
        roadsAreGcj02: Boolean = false,
        signalStore: SignalApproachStore? = null,
        matchedSignal: SignalMatch? = null,
        liveLampStatus: Int = 0,
        routeSegmentsWgs84: List<RoadSegment> = emptyList(),
        zoomScale: Double = 1.0,
        baseCityRadiusM: Int = 245
    ): LiveMapBuiltFrame {
        val clampedZoom = zoomScale.coerceIn(0.40, 2.60)
        val basePpm = pixelsPerMeter(speedKph.coerceAtLeast(0.0), baseCityRadiusM) * clampedZoom
        val attempt1 = projectAtScale(
            latWgs84, lonWgs84, headingDeg, basePpm,
            rawRoadsWgs84, roadsAreGcj02, signalStore, matchedSignal, liveLampStatus, routeSegmentsWgs84
        )
        // Auto-zoom-out once only when user is at default 1.0x and the viewport is completely empty
        // (never flip-flop scale at a 3<->4 road boundary).
        if (clampedZoom in 0.95..1.05 && attempt1.segments.isEmpty() &&
            (rawRoadsWgs84.isNotEmpty() || routeSegmentsWgs84.isNotEmpty())
        ) {
            val wider = projectAtScale(
                latWgs84, lonWgs84, headingDeg, basePpm * 0.52,
                rawRoadsWgs84, roadsAreGcj02, signalStore, matchedSignal, liveLampStatus, routeSegmentsWgs84
            )
            if (wider.segments.isNotEmpty()) return wider
        }
        return attempt1
    }

    private data class RouteChain(
        val roadClass: Int,
        val pts: MutableList<Pair<Double, Double>>
    )

    private fun perpDist(px: Double, py: Double, ax: Double, ay: Double, bx: Double, by: Double): Double {
        val dx = bx - ax
        val dy = by - ay
        val len = hypot(dx, dy)
        if (len < 1e-6) return hypot(px - ax, py - ay)
        return kotlin.math.abs(dx * (ay - py) - (ax - px) * dy) / len
    }

    private fun douglasPeucker(pts: List<Pair<Double, Double>>, epsilon: Double): List<Pair<Double, Double>> {
        if (pts.size <= 2) return pts
        val a = pts.first()
        val b = pts.last()
        var maxDist = -1.0
        var maxIdx = -1
        for (i in 1 until pts.size - 1) {
            val d = perpDist(pts[i].first, pts[i].second, a.first, a.second, b.first, b.second)
            if (d > maxDist) {
                maxDist = d
                maxIdx = i
            }
        }
        if (maxDist > epsilon && maxIdx > 0) {
            val left = douglasPeucker(pts.subList(0, maxIdx + 1), epsilon)
            val right = douglasPeucker(pts.subList(maxIdx, pts.size), epsilon)
            return left.dropLast(1) + right
        }
        return listOf(a, b)
    }

    private fun buildSimplifiedRouteSegments(
        chains: List<RouteChain>,
        epsilon: Double
    ): List<LiveMapScreenSegment> {
        val out = ArrayList<LiveMapScreenSegment>(MAX_ROUTE_SEGMENTS)
        for (chain in chains) {
            val simp = douglasPeucker(chain.pts, epsilon)
            for (i in 0 until simp.size - 1) {
                val sx1 = simp[i].first.roundToInt()
                val sy1 = simp[i].second.roundToInt()
                val sx2 = simp[i + 1].first.roundToInt()
                val sy2 = simp[i + 1].second.roundToInt()
                if (hypot((sx2 - sx1).toDouble(), (sy2 - sy1).toDouble()) < 1.5) continue
                out += LiveMapScreenSegment(sx1, sy1, sx2, sy2, chain.roadClass)
            }
        }
        return out
    }

    private fun projectAtScale(
        latWgs84: Double,
        lonWgs84: Double,
        headingDeg: Double,
        ppm: Double,
        rawRoads: List<RoadSegment>,
        roadsAreGcj02: Boolean,
        signalStore: SignalApproachStore?,
        matchedSignal: SignalMatch?,
        liveLampStatus: Int,
        routeSegmentsWgs84: List<RoadSegment>
    ): LiveMapBuiltFrame {
        val rad = Math.toRadians(((headingDeg % 360.0) + 360.0) % 360.0)
        val cs = cos(rad)
        val sn = sin(rad)
        val center = if (roadsAreGcj02) GeoMath.wgs84ToGcj02(latWgs84, lonWgs84) else GeoPoint(latWgs84, lonWgs84)
        val mPerDegLat = 111_320.0
        val mPerDegLon = 111_320.0 * cos(Math.toRadians(center.lat))
        val mPerDegLonW = 111_320.0 * cos(Math.toRadians(latWgs84))

        // 1. Project & simplify active navigation route track (always WGS-84, guaranteed priority)
        val routeChains = ArrayList<RouteChain>(8)
        if (routeSegmentsWgs84.isNotEmpty()) {
            val viewRadiusM = (260.0 / ppm.coerceAtLeast(0.10)).coerceIn(400.0, 2200.0)
            val bboxDeg = maxOf(0.009, viewRadiusM / 95_000.0)
            val minLat = latWgs84 - bboxDeg
            val maxLat = latWgs84 + bboxDeg
            val minLon = lonWgs84 - bboxDeg
            val maxLon = lonWgs84 + bboxDeg
            for (seg in routeSegmentsWgs84) {
                if ((seg.lat1 < minLat && seg.lat2 < minLat) || (seg.lat1 > maxLat && seg.lat2 > maxLat) ||
                    (seg.lon1 < minLon && seg.lon2 < minLon) || (seg.lon1 > maxLon && seg.lon2 > maxLon)
                ) continue
                val px1 = (seg.lon1 - lonWgs84) * mPerDegLonW * ppm
                val py1 = (seg.lat1 - latWgs84) * mPerDegLat * ppm
                val px2 = (seg.lon2 - lonWgs84) * mPerDegLonW * ppm
                val py2 = (seg.lat2 - latWgs84) * mPerDegLat * ppm

                val rx1 = px1 * cs - py1 * sn
                val ry1 = px1 * sn + py1 * cs
                val rx2 = px2 * cs - py2 * sn
                val ry2 = px2 * sn + py2 * cs

                val clipped = GeoMath.clipLineToRect(
                    CENTER + rx1, CENTER - ry1,
                    CENTER + rx2, CENTER - ry2,
                    -120.0, -120.0, SCREEN_SIZE + 120.0, SCREEN_SIZE + 120.0
                ) ?: continue
                val cls = seg.roadClass.coerceIn(ROAD_CLASS_ROUTE_CLEAR, ROAD_CLASS_ROUTE_JAM)
                val lastChain = routeChains.lastOrNull()
                if (lastChain != null && lastChain.roadClass == cls &&
                    hypot(clipped.x1 - lastChain.pts.last().first, clipped.y1 - lastChain.pts.last().second) <= 2.5
                ) {
                    lastChain.pts += clipped.x2 to clipped.y2
                } else {
                    routeChains += RouteChain(cls, mutableListOf(clipped.x1 to clipped.y1, clipped.x2 to clipped.y2))
                }
            }
        }
        var routeSegs = if (routeChains.isNotEmpty()) buildSimplifiedRouteSegments(routeChains, 2.0) else emptyList()
        if (routeSegs.size > MAX_ROUTE_SEGMENTS) {
            routeSegs = buildSimplifiedRouteSegments(routeChains, 4.5)
        }
        if (routeSegs.size > MAX_ROUTE_SEGMENTS) {
            // Preserve strict chronological order from vehicle forward so firmware trims smoothly at 35fps
            routeSegs = routeSegs.take(MAX_ROUTE_SEGMENTS)
        }

        // 2. Project surrounding vector road network (fills remaining slots up to MAX_SEGMENTS)
        val ranked = ArrayList<Pair<Double, LiveMapScreenSegment>>(128)
        for (seg in rawRoads) {
            val px1 = (seg.lon1 - center.lon) * mPerDegLon * ppm
            val py1 = (seg.lat1 - center.lat) * mPerDegLat * ppm
            val px2 = (seg.lon2 - center.lon) * mPerDegLon * ppm
            val py2 = (seg.lat2 - center.lat) * mPerDegLat * ppm

            val rx1 = px1 * cs - py1 * sn
            val ry1 = px1 * sn + py1 * cs
            val rx2 = px2 * cs - py2 * sn
            val ry2 = px2 * sn + py2 * cs

            val clipped = GeoMath.clipLineToRect(
                CENTER + rx1, CENTER - ry1,
                CENTER + rx2, CENTER - ry2,
                -120.0, -120.0, SCREEN_SIZE + 120.0, SCREEN_SIZE + 120.0
            ) ?: continue

            val sx1 = clipped.x1.roundToInt()
            val sy1 = clipped.y1.roundToInt()
            val sx2 = clipped.x2.roundToInt()
            val sy2 = clipped.y2.roundToInt()
            if (hypot((sx2 - sx1).toDouble(), (sy2 - sy1).toDouble()) < 2.0) continue

            val midDist = hypot((clipped.x1 + clipped.x2) * 0.5 - CENTER, (clipped.y1 + clipped.y2) * 0.5 - CENTER)
            if (midDist > CLIP_RADIUS + 115.0) continue
            val priority = -seg.roadClass * 900.0 + midDist
            ranked += priority to LiveMapScreenSegment(sx1, sy1, sx2, sy2, seg.roadClass.coerceIn(0, 3))
        }
        ranked.sortBy { it.first }
        val bgBudget = (MAX_SEGMENTS - routeSegs.size).coerceAtLeast(0)
        val finalSegs = ArrayList<LiveMapScreenSegment>(routeSegs.size + min(bgBudget, ranked.size)).apply {
            addAll(routeSegs)
            for (i in 0 until min(bgBudget, ranked.size)) add(ranked[i].second)
        }

        // Traffic-signal markers (always WGS-84)
        val screenSigs = ArrayList<Pair<Double, LiveMapScreenSignal>>()
        val seenSig = HashSet<Long>()

        fun addSignal(id: Long, sLat: Double, sLon: Double, status: Int) {
            if (!seenSig.add(id)) return
            val px = (sLon - lonWgs84) * mPerDegLonW * ppm
            val py = (sLat - latWgs84) * mPerDegLat * ppm
            val rx = px * cs - py * sn
            val ry = px * sn + py * cs
            val distPx = hypot(rx, ry)
            if (distPx > CLIP_RADIUS + 110.0) return
            val prio = if (status > 0) -10_000.0 + distPx else distPx
            screenSigs += prio to LiveMapScreenSignal(CENTER + rx.roundToInt(), CENTER - ry.roundToInt(), status)
        }

        if (matchedSignal != null) {
            val st = if (liveLampStatus == 2 || liveLampStatus == 4 || liveLampStatus == 8) liveLampStatus else 0
            addSignal(matchedSignal.signalId, matchedSignal.signalLat, matchedSignal.signalLon, st)
        }
        if (signalStore != null) {
            for (app in signalStore.queryNearby(latWgs84, lonWgs84)) {
                addSignal(app.signalId, app.signalLat, app.signalLon, 0)
            }
        }
        screenSigs.sortBy { it.first }
        val finalSigs = screenSigs.take(MAX_SIGNALS).map { it.second }
        return LiveMapBuiltFrame(finalSegs, finalSigs, ppm)
    }

    /**
     * Encode into an FFE2 "NB" v2 type=2 binary packet (always <= 504 bytes).
     * Header bytes 6..7 carry headingTenths (0..3599, or 0xFFFF if unknown) for the 1.75" rotating compass.
     */
    fun encodePacket(
        segments: List<LiveMapScreenSegment>,
        signals: List<LiveMapScreenSignal>,
        speedKph: Double,
        ppm: Double,
        headingDeg: Double? = null,
        clear: Boolean = false,
        zoomX100: Int = 100,
        stepRightDm: Int = 0,
        stepFwdDm: Int = 0,
        hasStepDelta: Boolean = false,
        samePosRefresh: Boolean = false
    ): ByteArray {
        if (clear) {
            val bb = ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
            bb.put(0x4E.toByte()).put(0x42.toByte())
            bb.put(2).put(PACKET_TYPE_LIVEMAP.toByte())
            bb.put(0).put(0x02)
            bb.putShort(0xFFFF.toShort()).putShort(100.toShort()).putShort(0).putShort(0)
            bb.putShort(0).putShort(0).putShort(0).putShort(1).putShort(0)
            return bb.array()
        }
        val nSig = min(MAX_SIGNALS, signals.size)
        val maxSegsForBudget = ((480 - nSig * SIG_WIRE_BYTES) / SEG_WIRE_BYTES).coerceAtMost(MAX_SEGMENTS)
        val nSeg = min(maxSegsForBudget, segments.size)
        val payloadLen = nSeg * SEG_WIRE_BYTES + nSig * SIG_WIRE_BYTES
        val speedTenths = (speedKph.coerceIn(0.0, 200.0) * 10.0).roundToInt()
        val ppmX100 = (ppm.coerceIn(0.10, 5.0) * 100.0).roundToInt()
        val hdgTenths = if (headingDeg != null && headingDeg.isFinite()) {
            ((((headingDeg % 360.0) + 360.0) % 360.0) * 10.0).roundToInt().coerceIn(0, 3599)
        } else 0xFFFF
        val wireZoom = zoomX100.coerceIn(40, 260)
        // bit0=LAST/VALID, bit2=HAS_STEP_DELTA, bit3=SAME_POS_REFRESH (preserve receiver glide across non-position refreshes)
        val wireFlags = 0x01 or (if (hasStepDelta) 0x04 else 0) or (if (samePosRefresh && !hasStepDelta) 0x08 else 0)

        val bb = ByteBuffer.allocate(HEADER_BYTES + payloadLen).order(ByteOrder.LITTLE_ENDIAN)
        bb.put(0x4E.toByte()).put(0x42.toByte()) // 0..1 "NB"
        bb.put(2)                                 // 2 version=2
        bb.put(PACKET_TYPE_LIVEMAP.toByte())      // 3 type=2
        bb.put(0)                                 // 4 areaId=0
        bb.put(wireFlags.toByte())                // 5 flags
        bb.putShort(hdgTenths.toShort())          // 6..7 heading in 0.1 deg (0..3599 or 0xFFFF)
        bb.putShort(wireZoom.toShort())           // 8..9 zoom_x100 (40..260)
        bb.putShort(nSeg.toShort())               // 10..11 seg count
        bb.putShort(nSig.toShort())               // 12..13 sig count
        bb.putShort(speedTenths.toShort())        // 14..15 speed in 0.1 km/h
        bb.putShort(ppmX100.toShort())            // 16..17 ppm * 100
        if (hasStepDelta) {
            bb.putShort(stepRightDm.coerceIn(-32000, 32000).toShort()) // 18..19 rightward step in 0.1m
            bb.putShort(stepFwdDm.coerceIn(-32000, 32000).toShort())   // 20..21 forward step in 0.1m
        } else {
            bb.putShort(0)                        // 18..19 legacy chunkIndex
            bb.putShort(1)                        // 20..21 legacy chunkTotal
        }
        bb.putShort(payloadLen.toShort())         // 22..23 payload len (<= 480)
        for (i in 0 until nSeg) {
            val s = segments[i]
            bb.putShort(s.sx1.coerceIn(-1024, 1400).toShort())
            bb.putShort(s.sy1.coerceIn(-1024, 1400).toShort())
            bb.putShort(s.sx2.coerceIn(-1024, 1400).toShort())
            bb.putShort(s.sy2.coerceIn(-1024, 1400).toShort())
            bb.put(s.roadClass.coerceIn(0, ROAD_CLASS_ROUTE_JAM).toByte())
        }
        for (i in 0 until nSig) {
            val m = signals[i]
            bb.putShort(m.sx.coerceIn(-1024, 1400).toShort())
            bb.putShort(m.sy.coerceIn(-1024, 1400).toShort())
            bb.put(m.statusCode.toByte())
        }
        return bb.array()
    }
}
