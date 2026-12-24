package com.roundmap.link175

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.sqrt

data class GeoPoint(val lat: Double, val lon: Double)

data class ClippedLine(val x1: Double, val y1: Double, val x2: Double, val y2: Double)

object GeoMath {
    private const val EARTH_A = 6378245.0
    private const val EARTH_EE = 0.00669342162296594323
    private const val EARTH_R = 6371000.0

    fun isOutOfChina(lat: Double, lon: Double): Boolean =
        lon < 72.004 || lon > 137.8347 || lat < 0.8293 || lat > 55.8271

    fun wgs84ToGcj02(lat: Double, lon: Double): GeoPoint {
        if (isOutOfChina(lat, lon)) return GeoPoint(lat, lon)
        var dLat = transformLat(lon - 105.0, lat - 35.0)
        var dLon = transformLon(lon - 105.0, lat - 35.0)
        val radLat = lat / 180.0 * PI
        var magic = sin(radLat)
        magic = 1.0 - EARTH_EE * magic * magic
        val sqrtMagic = sqrt(magic)
        dLat = (dLat * 180.0) / ((EARTH_A * (1.0 - EARTH_EE)) / (magic * sqrtMagic) * PI)
        dLon = (dLon * 180.0) / (EARTH_A / sqrtMagic * cos(radLat) * PI)
        return GeoPoint(lat + dLat, lon + dLon)
    }

    fun gcj02ToWgs84(gcjLat: Double, gcjLon: Double): GeoPoint {
        if (isOutOfChina(gcjLat, gcjLon)) return GeoPoint(gcjLat, gcjLon)
        var wLat = gcjLat
        var wLon = gcjLon
        repeat(4) {
            val g = wgs84ToGcj02(wLat, wLon)
            wLat += gcjLat - g.lat
            wLon += gcjLon - g.lon
        }
        return GeoPoint(wLat, wLon)
    }

    fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat * 0.5) * sin(dLat * 0.5) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
            sin(dLon * 0.5) * sin(dLon * 0.5)
        return 2.0 * EARTH_R * atan2(sqrt(a), sqrt((1.0 - a).coerceAtLeast(0.0)))
    }

    fun headingDeltaDeg(a: Double, b: Double): Double {
        var d = (a - b) % 360.0
        if (d > 180.0) d -= 360.0
        if (d < -180.0) d += 360.0
        return abs(d)
    }

    fun headingCardinalZh(headingDeg: Double): String {
        val h = ((headingDeg % 360.0) + 360.0) % 360.0
        val idx = ((h + 22.5) / 45.0).toInt() % 8
        return arrayOf("北", "东北", "东", "东南", "南", "西南", "西", "西北")[idx]
    }

    fun cellCoord(coordE5: Int, cellSizeE5: Int): Int =
        floor(coordE5.toDouble() / cellSizeE5.toDouble()).toInt()

    fun cellKey(latCell: Int, lonCell: Int): Long =
        (latCell.toLong() shl 32) or (lonCell.toLong() and 0xFFFF_FFFFL)

    /**
     * Exact Liang-Barsky segment clipping against axis-aligned rectangle [minX..maxX] x [minY..maxY].
     * Ensures long expressway/arterial segments crossing the circular viewport are never dropped or distorted.
     */
    fun clipLineToRect(
        x1: Double,
        y1: Double,
        x2: Double,
        y2: Double,
        minX: Double,
        minY: Double,
        maxX: Double,
        maxY: Double
    ): ClippedLine? {
        val dx = x2 - x1
        val dy = y2 - y1
        var t0 = 0.0
        var t1 = 1.0

        fun clipEdge(p: Double, q: Double): Boolean {
            if (p == 0.0) return q >= 0.0
            val r = q / p
            if (p < 0.0) {
                if (r > t1) return false
                if (r > t0) t0 = r
            } else {
                if (r < t0) return false
                if (r < t1) t1 = r
            }
            return true
        }

        if (!clipEdge(-dx, x1 - minX)) return null
        if (!clipEdge(dx, maxX - x1)) return null
        if (!clipEdge(-dy, y1 - minY)) return null
        if (!clipEdge(dy, maxY - y1)) return null
        if (t1 < t0) return null

        return ClippedLine(
            x1 = x1 + t0 * dx,
            y1 = y1 + t0 * dy,
            x2 = x1 + t1 * dx,
            y2 = y1 + t1 * dy
        )
    }

    private fun transformLat(x: Double, y: Double): Double {
        var r = -100.0 + 2.0 * x + 3.0 * y + 0.2 * y * y + 0.1 * x * y + 0.2 * sqrt(abs(x))
        r += (20.0 * sin(6.0 * x * PI) + 20.0 * sin(2.0 * x * PI)) * 2.0 / 3.0
        r += (20.0 * sin(y * PI) + 40.0 * sin(y / 3.0 * PI)) * 2.0 / 3.0
        r += (160.0 * sin(y / 12.0 * PI) + 320.0 * sin(y * PI / 30.0)) * 2.0 / 3.0
        return r
    }

    private fun transformLon(x: Double, y: Double): Double {
        var r = 300.0 + x + 2.0 * y + 0.1 * x * x + 0.1 * x * y + 0.1 * sqrt(abs(x))
        r += (20.0 * sin(6.0 * x * PI) + 20.0 * sin(2.0 * x * PI)) * 2.0 / 3.0
        r += (20.0 * sin(x * PI) + 40.0 * sin(x / 3.0 * PI)) * 2.0 / 3.0
        r += (150.0 * sin(x / 12.0 * PI) + 300.0 * sin(x / 30.0 * PI)) * 2.0 / 3.0
        return r
    }
}
