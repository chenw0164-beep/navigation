package com.roundmap.link175

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class RoundCastCoreTest {

    @Test
    fun liangBarskyClipsLongHighwayCrossingViewport() {
        // Long diagonal highway crossing center (180,180) from far outside viewport
        val clipped = GeoMath.clipLineToRect(-500.0, -500.0, 900.0, 900.0, -8.0, -8.0, 368.0, 368.0)
        assertNotNull(clipped)
        assertEquals(-8.0, clipped!!.x1, 1e-6)
        assertEquals(-8.0, clipped.y1, 1e-6)
        assertEquals(368.0, clipped.x2, 1e-6)
        assertEquals(368.0, clipped.y2, 1e-6)
    }

    @Test
    fun autoDayNightScheduleHandlesNormalAndOvernightWindows() {
        assertTrue(RoundCastSettings.isDaylightMinute(7 * 60, 7 * 60, 19 * 60))
        assertTrue(RoundCastSettings.isDaylightMinute(14 * 60 + 30, 7 * 60, 19 * 60))
        assertFalse(RoundCastSettings.isDaylightMinute(19 * 60, 7 * 60, 19 * 60))
        assertFalse(RoundCastSettings.isDaylightMinute(2 * 60, 7 * 60, 19 * 60))

        val s = RoundCastSettings(screenDisplayMode = ScreenDisplayMode.AUTO, dayStartMinute = 7 * 60, nightStartMinute = 19 * 60)
        assertFalse(s.effectiveScreenDark(12 * 60))
        assertTrue(s.effectiveScreenDark(21 * 60))
    }

    @Test
    fun mvtTileDecoderParsesTransportationAndChineseRoadName() {
        // Build minimal valid MVT v2 PBF with `transportation` layer + `name:zh`="南五大街", `class`="minor"
        fun writeVarint(out: ByteArrayOutputStream, v: Long) {
            var x = v
            while (true) {
                if ((x and 0x7FL.inv()) == 0L) {
                    out.write(x.toInt())
                    return
                }
                out.write(((x and 0x7F) or 0x80).toInt())
                x = x ushr 7
            }
        }
        fun writeBytes(out: ByteArrayOutputStream, field: Int, bytes: ByteArray) {
            writeVarint(out, ((field shl 3) or 2).toLong())
            writeVarint(out, bytes.size.toLong())
            out.write(bytes)
        }
        fun writeStringValue(s: String): ByteArray {
            val b = ByteArrayOutputStream()
            writeBytes(b, 1, s.toByteArray(Charsets.UTF_8))
            return b.toByteArray()
        }
        fun zigzag(n: Int): Long = ((n shl 1) xor (n shr 31)).toLong() and 0xFFFF_FFFFL

        // Geometry: MoveTo(1) (2048, 2048), LineTo(1) (+200, 0)
        val geomBuf = ByteArrayOutputStream()
        writeVarint(geomBuf, ((1 shl 3) or 1).toLong())
        writeVarint(geomBuf, zigzag(2048))
        writeVarint(geomBuf, zigzag(2048))
        writeVarint(geomBuf, ((1 shl 3) or 2).toLong())
        writeVarint(geomBuf, zigzag(200))
        writeVarint(geomBuf, zigzag(0))

        val tagsBuf = ByteArrayOutputStream()
        writeVarint(tagsBuf, 0); writeVarint(tagsBuf, 0) // class=minor
        writeVarint(tagsBuf, 1); writeVarint(tagsBuf, 1) // name:zh=南五大街

        val featBuf = ByteArrayOutputStream()
        writeBytes(featBuf, 2, tagsBuf.toByteArray())
        writeVarint(featBuf, ((3 shl 3) or 0).toLong()); writeVarint(featBuf, 2) // LINESTRING
        writeBytes(featBuf, 4, geomBuf.toByteArray())

        val layerBuf = ByteArrayOutputStream()
        writeBytes(layerBuf, 1, "transportation".toByteArray(Charsets.UTF_8))
        writeBytes(layerBuf, 2, featBuf.toByteArray())
        writeBytes(layerBuf, 3, "class".toByteArray(Charsets.UTF_8))
        writeBytes(layerBuf, 3, "name:zh".toByteArray(Charsets.UTF_8))
        writeBytes(layerBuf, 4, writeStringValue("minor"))
        writeBytes(layerBuf, 4, writeStringValue("南五大街"))
        writeVarint(layerBuf, ((5 shl 3) or 0).toLong()); writeVarint(layerBuf, 4096)

        val tileBuf = ByteArrayOutputStream()
        writeBytes(tileBuf, 3, layerBuf.toByteArray())

        val tile = MvtTileDecoder.decode(tileBuf.toByteArray(), 13365, 7120, 14)
        assertEquals(1, tile.segments.size)
        assertEquals(0, tile.segments[0].roadClass)
        assertEquals(1, tile.namedSegments.size)
        assertEquals("南五大街", tile.namedSegments[0].name)

        val midLat = (tile.segments[0].lat1 + tile.segments[0].lat2) * 0.5
        val midLon = (tile.segments[0].lon1 + tile.segments[0].lon2) * 0.5
        val nearest = MvtTileDecoder.findNearestRoadName(midLat, midLon, tile.namedSegments)
        assertEquals("南五大街", nearest)
    }

    @Test
    fun liveMapEncoderFits52SegmentsAndEncodesHeadingInHeader() {
        val segs = List(60) { i -> LiveMapScreenSegment(10 + i, 20, 40 + i, 60, i % 4) }
        val pkt = LiveMapFrameEncoder.encodePacket(segs, emptyList(), speedKph = 36.5, ppm = 0.72, headingDeg = 135.4)
        assertTrue("Packet must fit MTU 517 single write (<=504B), got ${pkt.size}", pkt.size <= 504)
        val bb = ByteBuffer.wrap(pkt).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0x4E.toByte(), bb.get(0))
        assertEquals(0x42.toByte(), bb.get(1))
        assertEquals(2.toByte(), bb.get(2))
        assertEquals(2.toByte(), bb.get(3))
        assertEquals(1354, bb.getShort(6).toInt() and 0xFFFF)
        assertEquals(52, bb.getShort(10).toInt() and 0xFFFF)
        assertEquals(365, bb.getShort(14).toInt() and 0xFFFF)
        assertEquals(72, bb.getShort(16).toInt() and 0xFFFF)
        assertEquals(52 * 9, bb.getShort(22).toInt() and 0xFFFF)
    }

    @Test
    fun gcj02ToWgs84RoundTripWithinTwoMeters() {
        val origLat = 22.905498
        val origLon = 113.664810
        val gcj = GeoMath.wgs84ToGcj02(origLat, origLon)
        val back = GeoMath.gcj02ToWgs84(gcj.lat, gcj.lon)
        val errM = GeoMath.haversineMeters(origLat, origLon, back.lat, back.lon)
        assertTrue("GCJ-02->WGS-84 round-trip error should be <2m, got ${errM}m", errM < 2.0)
    }

    @Test
    fun navJsonBudgetFitsWithin500BytesEvenWithSixLanes() {
        val js = org.json.JSONObject().apply {
            put("v", 2); put("ts", 1796970000000L); put("clock", "16:45")
            put("amap_connected", 1); put("status", "高德导航中"); put("nav_active", 1)
            put("arrived", 0); put("theme_mode", "light"); put("ui_layout", "roadmap"); put("bright", 90)
            put("road", "东莞大道辅路南段"); put("next_road", "鸿福路交叉口方向")
            put("act", 2); put("next_m", 350); put("dist_m", 8600); put("time_s", 780); put("eta", "16:58")
            put("spd", 48.5); put("lights", 7); put("spd_limit", 60); put("spd_limit_d", 120)
            put("cam_n", 1); put("cam_d", 240); put("tl_s", 22); put("tl_status", 2)
            put("lane_n", 6)
            put("lane_arrow", org.json.JSONArray(listOf(1, 0, 0, 0, 2, 2)))
            put("lane_opt", org.json.JSONArray(listOf(1, 0, 0, 0, 0, 0)))
            put("lane_rec_dir", org.json.JSONArray(listOf(2, 0, 0, 0, 0, 0)))
            put("lane_cur", 0); put("osm_sig_d", 150); put("osm_sig_ttl_ms", 3000)
            put("lat", 22.905498); put("lon", 113.664810); put("hdg", 135.4)
        }
        val fitted = RoundCastService.fitJsonToBudget(js, 500)
        assertTrue("JSON must fit <=500 bytes, got ${fitted.toByteArray(Charsets.UTF_8).size}",
            fitted.toByteArray(Charsets.UTF_8).size <= 500)
        val parsed = org.json.JSONObject(fitted)
        assertEquals(1, parsed.getInt("nav_active"))
        assertEquals(2, parsed.getInt("act"))
        assertEquals(350, parsed.getInt("next_m"))
        assertEquals(8600, parsed.getInt("dist_m"))
    }

    @Test
    fun amapType2RouteParserDecodesTrafficStatusAndRouteTrackSurvivesLiveMapEncoding() {
        val sampleJson = org.json.JSONObject(
            """
            {
              "highlightRoute": 1635235630,
              "info": {
                "1635235630": {
                  "segmentInfo": [
                    {
                      "linkInfo": [
                        {
                          "lon": [113.669926, 113.669996, 113.670081],
                          "lat": [22.902423, 22.902444, 22.902439],
                          "status": 1
                        },
                        {
                          "lon": [113.670081, 113.670250],
                          "lat": [22.902439, 22.902800],
                          "status": 2
                        },
                        {
                          "lon": [113.670250, 113.670500],
                          "lat": [22.902800, 22.903200],
                          "status": 3
                        }
                      ]
                    }
                  ]
                }
              }
            }
            """.trimIndent()
        )
        val (pathId, routeSegs) = AmapAidlBridge.parseType2RouteJson(sampleJson)
        assertEquals(1635235630L, pathId)
        assertEquals(4, routeSegs.size)
        assertEquals(LiveMapFrameEncoder.ROAD_CLASS_ROUTE_CLEAR, routeSegs[0].roadClass)
        assertEquals(LiveMapFrameEncoder.ROAD_CLASS_ROUTE_CLEAR, routeSegs[1].roadClass)
        assertEquals(LiveMapFrameEncoder.ROAD_CLASS_ROUTE_SLOW, routeSegs[2].roadClass)
        assertEquals(LiveMapFrameEncoder.ROAD_CLASS_ROUTE_JAM, routeSegs[3].roadClass)

        val carWgs = GeoMath.gcj02ToWgs84(22.902423, 113.669926)
        // Flood background with 80 dense roads to verify route segments are NEVER evicted
        val denseRoads = List(80) { i ->
            RoadSegment(
                carWgs.lat - 0.001 + i * 0.00002,
                carWgs.lon - 0.001,
                carWgs.lat - 0.001 + i * 0.00002,
                carWgs.lon + 0.001,
                3, 0
            )
        }
        val frame = LiveMapFrameEncoder.buildFrame(
            latWgs84 = carWgs.lat,
            lonWgs84 = carWgs.lon,
            headingDeg = 0.0,
            speedKph = 30.0,
            rawRoadsWgs84 = denseRoads,
            routeSegmentsWgs84 = routeSegs
        )
        assertTrue("Route track segments must survive dense city roads", frame.routeSegmentCount >= 3)
        assertTrue("Route track must be placed first in frame", frame.segments[0].roadClass >= 4)

        val pkt = LiveMapFrameEncoder.encodePacket(frame.segments, frame.signals, 30.0, frame.ppm, 0.0)
        assertTrue("Encoded LiveMap packet must fit <=504B, got ${pkt.size}", pkt.size <= 504)
        val bb = ByteBuffer.wrap(pkt).order(ByteOrder.LITTLE_ENDIAN)
        val nSeg = bb.getShort(10).toInt() and 0xFFFF
        val wireClasses = (0 until nSeg).map { idx -> bb.get(24 + idx * 9 + 8).toInt() and 0xFF }
        assertTrue("Encoded wire must preserve roadClass 4 (clear)", wireClasses.contains(4))
        assertTrue("Encoded wire must preserve roadClass 5 (slow)", wireClasses.contains(5))
        assertTrue("Encoded wire must preserve roadClass 6 (jam)", wireClasses.contains(6))
    }

    @Test
    fun liveMapZoomScaleEncodesZoomX100AndScalesPpm() {
        val seg = RoadSegment(22.9024, 113.6700, 22.9034, 113.6700, 2, 0)
        val f100 = LiveMapFrameEncoder.buildFrame(22.9024, 113.6700, 0.0, 30.0, listOf(seg), zoomScale = 1.0)
        val f180 = LiveMapFrameEncoder.buildFrame(22.9024, 113.6700, 0.0, 30.0, listOf(seg), zoomScale = 1.8)
        assertEquals(0.72, f100.ppm, 1e-6) // Never auto-zoom-out flip-flops when >=1 road is visible
        assertEquals(f100.ppm * 1.8, f180.ppm, 1e-6)
        val pkt = LiveMapFrameEncoder.encodePacket(f180.segments, emptyList(), 30.0, f180.ppm, 0.0, zoomX100 = 180)
        val bb = ByteBuffer.wrap(pkt).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(180, bb.getShort(8).toInt() and 0xFFFF)
    }

    @Test
    fun motionStabilizerBlocksIndoorTeleportDriftAndCompassJitter() {
        val stab = MapMotionStabilizer()
        val gpsLat = 22.905266
        val gpsLon = 113.664993
        val netLat = 22.904059 // 158m away coarse network fix (real indoor observation)
        val netLon = 113.664185

        // 1. Initial indoor GPS lock with compass at 295 deg
        val p0 = stab.update(
            nowElapMs = 10_000L, navActive = false,
            amapLat = Double.NaN, amapLon = Double.NaN, amapHeadingDeg = Double.NaN, amapSpeedKph = -1.0, amapLocAgeMs = Long.MAX_VALUE,
            gpsLat = gpsLat, gpsLon = gpsLon, gpsAccM = 12.0, gpsSpeedMps = 0.0, gpsBearingDeg = Double.NaN, gpsAgeMs = 500L,
            fallbackLat = netLat, fallbackLon = netLon, fallbackAccM = 116.0, fallbackAgeMs = 1_000L,
            hasCompass = true, compassDeg = 295.0
        )
        assertEquals(PoseSource.GPS_LIVE, p0.source)
        assertEquals(gpsLat, p0.lat, 1e-7)
        assertEquals(295.0, p0.headingDeg, 1e-3)

        // 2. GPS pauses for 20s and compass jitters +/-10 deg -> MUST NOT teleport 158m to network or spin map
        val p1 = stab.update(
            nowElapMs = 30_000L, navActive = false,
            amapLat = Double.NaN, amapLon = Double.NaN, amapHeadingDeg = Double.NaN, amapSpeedKph = -1.0, amapLocAgeMs = Long.MAX_VALUE,
            gpsLat = gpsLat, gpsLon = gpsLon, gpsAccM = 12.0, gpsSpeedMps = 0.0, gpsBearingDeg = Double.NaN, gpsAgeMs = 20_500L,
            fallbackLat = netLat, fallbackLon = netLon, fallbackAccM = 116.0, fallbackAgeMs = 500L,
            hasCompass = true, compassDeg = 305.0
        )
        assertEquals(PoseSource.GPS_HOLD, p1.source)
        assertEquals(gpsLat, p1.lat, 1e-7)
        assertEquals(295.0, p1.headingDeg, 1e-3)

        // 3. Even after 120s indoors, coarse network (>55m acc) MUST NOT teleport away from GPS anchor
        val p2 = stab.update(
            nowElapMs = 130_000L, navActive = false,
            amapLat = Double.NaN, amapLon = Double.NaN, amapHeadingDeg = Double.NaN, amapSpeedKph = -1.0, amapLocAgeMs = Long.MAX_VALUE,
            gpsLat = gpsLat, gpsLon = gpsLon, gpsAccM = 12.0, gpsSpeedMps = 0.0, gpsBearingDeg = Double.NaN, gpsAgeMs = 120_000L,
            fallbackLat = netLat, fallbackLon = netLon, fallbackAccM = 116.0, fallbackAgeMs = 500L,
            hasCompass = true, compassDeg = 286.0
        )
        assertEquals(PoseSource.GPS_HOLD, p2.source)
        assertEquals(gpsLat, p2.lat, 1e-7)
        assertEquals(295.0, p2.headingDeg, 1e-3)

        // 4. Stationary GPS drift of ~8m stays anchored cleanly
        val p3 = stab.update(
            nowElapMs = 132_000L, navActive = false,
            amapLat = Double.NaN, amapLon = Double.NaN, amapHeadingDeg = Double.NaN, amapSpeedKph = -1.0, amapLocAgeMs = Long.MAX_VALUE,
            gpsLat = gpsLat + 0.00007, gpsLon = gpsLon, gpsAccM = 12.0, gpsSpeedMps = 0.2, gpsBearingDeg = 120.0, gpsAgeMs = 200L,
            fallbackLat = netLat, fallbackLon = netLon, fallbackAccM = 116.0, fallbackAgeMs = 500L,
            hasCompass = true, compassDeg = 290.0
        )
        assertEquals(gpsLat, p3.lat, 1e-7)

        // 5. Driving at 10 m/s (36 km/h) heading 90 deg locks driving heading; stopping at red light holds 90 deg!
        val p4 = stab.update(
            nowElapMs = 140_000L, navActive = false,
            amapLat = Double.NaN, amapLon = Double.NaN, amapHeadingDeg = Double.NaN, amapSpeedKph = -1.0, amapLocAgeMs = Long.MAX_VALUE,
            gpsLat = gpsLat + 0.001, gpsLon = gpsLon + 0.001, gpsAccM = 8.0, gpsSpeedMps = 10.0, gpsBearingDeg = 90.0, gpsAgeMs = 100L,
            fallbackLat = netLat, fallbackLon = netLon, fallbackAccM = 116.0, fallbackAgeMs = 500L,
            hasCompass = true, compassDeg = 210.0
        )
        val p5 = stab.update(
            nowElapMs = 141_000L, navActive = false,
            amapLat = Double.NaN, amapLon = Double.NaN, amapHeadingDeg = Double.NaN, amapSpeedKph = -1.0, amapLocAgeMs = Long.MAX_VALUE,
            gpsLat = gpsLat + 0.0011, gpsLon = gpsLon + 0.0011, gpsAccM = 8.0, gpsSpeedMps = 10.0, gpsBearingDeg = 90.0, gpsAgeMs = 100L,
            fallbackLat = netLat, fallbackLon = netLon, fallbackAccM = 116.0, fallbackAgeMs = 500L,
            hasCompass = true, compassDeg = 210.0
        )
        assertTrue("Driving heading should converge quickly toward 90 deg, got ${p5.headingDeg}",
            GeoMath.headingDeltaDeg(p5.headingDeg, 90.0) < 15.0)
        // Stopped at red light: compass says 210 deg, MUST hold driving heading!
        val p6 = stab.update(
            nowElapMs = 155_000L, navActive = false,
            amapLat = Double.NaN, amapLon = Double.NaN, amapHeadingDeg = Double.NaN, amapSpeedKph = -1.0, amapLocAgeMs = Long.MAX_VALUE,
            gpsLat = gpsLat + 0.0011, gpsLon = gpsLon + 0.0011, gpsAccM = 8.0, gpsSpeedMps = 0.0, gpsBearingDeg = Double.NaN, gpsAgeMs = 200L,
            fallbackLat = netLat, fallbackLon = netLon, fallbackAccM = 116.0, fallbackAgeMs = 500L,
            hasCompass = true, compassDeg = 210.0
        )
        assertEquals(p5.headingDeg, p6.headingDeg, 1e-6)
        assertTrue(p4.speedKph >= 35.0)
    }

    @Test
    fun pcmapArchiveBinarySearchAndCatalogParserWorkEndToEnd() {
        val dir = java.nio.file.Files.createTempDirectory("pcmap_test").toFile()
        try {
            val file = java.io.File(dir, "guangdong.pcmap")
            val payload1 = byteArrayOf(0x11, 0x22, 0x33, 0x44)
            val payload2 = "DONGGUAN_MVT_TILE".toByteArray(Charsets.UTF_8)
            val k1 = (13364 shl 14) or 7119
            val k2 = (13365 shl 14) or 7120
            val dataStart = 16L + 2 * 16L
            val bb = ByteBuffer.allocate((dataStart + payload1.size + payload2.size).toInt())
                .order(ByteOrder.LITTLE_ENDIAN)
            bb.put(PcmapArchiveReader.MAGIC)
            bb.putInt(2)
            bb.putInt(14)
            bb.putInt(k1); bb.putInt(payload1.size); bb.putLong(dataStart)
            bb.putInt(k2); bb.putInt(payload2.size); bb.putLong(dataStart + payload1.size)
            bb.put(payload1)
            bb.put(payload2)
            file.writeBytes(bb.array())

            assertEquals(2, PcmapArchiveReader.validateHeader(file))
            assertTrue(payload1.contentEquals(PcmapArchiveReader.readTile(file, 13364, 7119)))
            assertTrue(payload2.contentEquals(PcmapArchiveReader.readTile(file, 13365, 7120)))
            assertEquals(null, PcmapArchiveReader.readTile(file, 13365, 7121))

            val catalogJson = """
                {
                  "schema": 1,
                  "format": "PCMAP001",
                  "zoom": 14,
                  "release": "maps-2026-12-11",
                  "date": "2026-12-11",
                  "provinces": [
                    {
                      "id": "guangdong",
                      "name": "广东省",
                      "bytes": 39845120,
                      "sha256": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
                    }
                  ]
                }
            """.trimIndent()
            val cat = OfflinePcmapRepository.parseCatalogJson(catalogJson)
            assertEquals("maps-2026-12-11", cat.release)
            assertEquals(1, cat.provinces.size)
            assertEquals("广东省", cat.provinces[0].name)
            assertEquals(
                "https://github.com/chenw0164-beep/roundmap-offline-maps/releases/download/maps-2026-12-11/guangdong.pcmap",
                OfflinePcmapRepository.provinceDownloadUrl(cat.release, cat.provinces[0].id)
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun signalApproachStoreV2CompactArchiveLoadsAndMatchesApproach() {
        val dir = java.nio.file.Files.createTempDirectory("als1_v2_test").toFile()
        try {
            val file = java.io.File(dir, "china-signals.als1")
            val cellSize = 500
            val sLatE5 = 2290550
            val sLonE5 = 11366500
            val aLatE5 = 2290460 // ~100m south of signal
            val aLonE5 = 11366500
            val lc = GeoMath.cellCoord(aLatE5, cellSize)
            val rc = GeoMath.cellCoord(aLonE5, cellSize)
            val origLat = lc * cellSize
            val origLon = rc * cellSize

            val bb = ByteBuffer.allocate(24 + 16 + 12).order(ByteOrder.LITTLE_ENDIAN)
            bb.put('A'.code.toByte()).put('L'.code.toByte()).put('S'.code.toByte()).put('1'.code.toByte())
            bb.putShort(2) // version 2 compact
            bb.putShort(0) // flags
            bb.putInt(cellSize)
            bb.putInt(1) // cellCount
            bb.putInt(1) // recordCount
            bb.putInt(0) // reserved
            bb.putLong(GeoMath.cellKey(lc, rc))
            bb.putInt(0) // offset
            bb.putInt(1) // count
            bb.putShort((sLatE5 - origLat).toShort())
            bb.putShort((sLonE5 - origLon).toShort())
            bb.putShort((aLatE5 - origLat).toShort())
            bb.putShort((aLonE5 - origLon).toShort())
            bb.putShort(0) // heading 0.0 deg (North)
            bb.putShort(((100 and 0x0FFF) or (2 shl 12)).toShort()) // dist=100m, roadClass=2
            file.writeBytes(bb.array())

            val store = SignalApproachStore.open(file)
            assertNotNull(store)
            assertEquals(2, store!!.version)
            assertEquals(1, store.recordCount)

            val matcher = SignalApproachMatcher()
            val match = matcher.update(
                store = store,
                lat = aLatE5 / 1e5,
                lon = aLonE5 / 1e5,
                headingDeg = 2.0,
                speedMps = 8.0,
                accuracyM = 8.0,
                nowMs = 10_000L
            )
            assertNotNull(match)
            assertEquals(100, match!!.distanceM)
            assertEquals(2, match.roadClass)
            store.close()
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun amapPollPolicyEliminatesSteadyStateSpamAndRenewsTokenAt45Min() {
        val t0 = 100_000L
        // 1. Initial status fetch right after connect
        assertEquals(
            AmapPollAction.CMD_STATUS_5,
            AmapPollPolicy.decide(
                nowElapMs = t0 + 300L,
                authObtainedElapMs = t0,
                lastCallbackElapMs = 0L,
                lastCmd5ElapMs = 0L,
                lastCmd7ElapMs = 0L,
                navActive = false,
                hasRouteSegments = false,
                initialStatusPending = true
            )
        )
        // 2. Active navigation WITH route and fresh callbacks (<8s): ZERO polling!
        assertEquals(
            AmapPollAction.NONE,
            AmapPollPolicy.decide(
                nowElapMs = t0 + 30_000L,
                authObtainedElapMs = t0,
                lastCallbackElapMs = t0 + 28_000L,
                lastCmd5ElapMs = t0 + 300L,
                lastCmd7ElapMs = t0 + 1_000L,
                navActive = true,
                hasRouteSegments = true,
                initialStatusPending = false
            )
        )
        // 3. Active navigation MISSING route: fetch cmd=7 once, then rate-limit for 10s
        assertEquals(
            AmapPollAction.CMD_ROUTE_7,
            AmapPollPolicy.decide(
                nowElapMs = t0 + 30_000L,
                authObtainedElapMs = t0,
                lastCallbackElapMs = t0 + 29_000L,
                lastCmd5ElapMs = t0 + 300L,
                lastCmd7ElapMs = 0L,
                navActive = true,
                hasRouteSegments = false,
                initialStatusPending = false
            )
        )
        assertEquals(
            AmapPollAction.NONE,
            AmapPollPolicy.decide(
                nowElapMs = t0 + 35_000L,
                authObtainedElapMs = t0,
                lastCallbackElapMs = t0 + 34_000L,
                lastCmd5ElapMs = t0 + 300L,
                lastCmd7ElapMs = t0 + 30_000L,
                navActive = true,
                hasRouteSegments = false,
                initialStatusPending = false
            )
        )
        // 4. Parked silence >=8s: single low-rate cmd=5 probe, then quiet for 10s
        assertEquals(
            AmapPollAction.CMD_STATUS_5,
            AmapPollPolicy.decide(
                nowElapMs = t0 + 50_000L,
                authObtainedElapMs = t0,
                lastCallbackElapMs = t0 + 40_000L,
                lastCmd5ElapMs = t0 + 300L,
                lastCmd7ElapMs = t0 + 1_000L,
                navActive = true,
                hasRouteSegments = true,
                initialStatusPending = false
            )
        )
        assertEquals(
            AmapPollAction.NONE,
            AmapPollPolicy.decide(
                nowElapMs = t0 + 55_000L,
                authObtainedElapMs = t0,
                lastCallbackElapMs = t0 + 40_000L,
                lastCmd5ElapMs = t0 + 50_000L,
                lastCmd7ElapMs = t0 + 1_000L,
                navActive = true,
                hasRouteSegments = true,
                initialStatusPending = false
            )
        )
        // 5. New nav session triggers one-shot cmd=5 to arm structuredNavigation (lanes/cameras/lights)
        assertEquals(
            AmapPollAction.CMD_STATUS_5,
            AmapPollPolicy.decide(
                nowElapMs = t0 + 30_000L,
                authObtainedElapMs = t0,
                lastCallbackElapMs = t0 + 29_500L,
                lastCmd5ElapMs = t0 + 300L,
                lastCmd7ElapMs = t0 + 1_000L,
                navActive = true,
                hasRouteSegments = true,
                initialStatusPending = false,
                navSessionCmd5Pending = true
            )
        )
        // 6. Active traffic-light countdown: zero poll while fresh (<3.5s), early cmd=5 probe at >=3.5s
        assertEquals(
            AmapPollAction.NONE,
            AmapPollPolicy.decide(
                nowElapMs = t0 + 40_000L,
                authObtainedElapMs = t0,
                lastCallbackElapMs = t0 + 39_000L,
                lastCmd5ElapMs = t0 + 300L,
                lastCmd7ElapMs = t0 + 1_000L,
                navActive = true,
                hasRouteSegments = true,
                initialStatusPending = false,
                hasActiveTrafficLight = true,
                lastTrafficLightElapMs = t0 + 38_500L
            )
        )
        assertEquals(
            AmapPollAction.CMD_STATUS_5,
            AmapPollPolicy.decide(
                nowElapMs = t0 + 42_500L,
                authObtainedElapMs = t0,
                lastCallbackElapMs = t0 + 41_500L, // type=4 still arriving, but traffic light paused 4s!
                lastCmd5ElapMs = t0 + 300L,
                lastCmd7ElapMs = t0 + 1_000L,
                navActive = true,
                hasRouteSegments = true,
                initialStatusPending = false,
                hasActiveTrafficLight = true,
                lastTrafficLightElapMs = t0 + 38_500L
            )
        )
        // 7. Proactive token renewal at 45 minutes (before AMap's 60-min expiration)
        assertEquals(
            AmapPollAction.REAUTH,
            AmapPollPolicy.decide(
                nowElapMs = t0 + AmapPollPolicy.TOKEN_PROACTIVE_REFRESH_MS,
                authObtainedElapMs = t0,
                lastCallbackElapMs = t0 + AmapPollPolicy.TOKEN_PROACTIVE_REFRESH_MS - 1_000L,
                lastCmd5ElapMs = t0,
                lastCmd7ElapMs = t0,
                navActive = true,
                hasRouteSegments = true,
                initialStatusPending = false
            )
        )
    }

    @Test
    fun longStopNavFreshnessSurvivesParkingAndPromotesLiveGpsOnTakeoff() {
        val snap = AmapNavSnapshot(
            amapConnected = true,
            navActive = true,
            navUpdatedMs = 1_000_000L,
            navUpdatedElapMs = 50_000L,
            trafficLightSeconds = 12L,
            trafficLightStatus = 2,
            trafficLightUpdatedMs = 1_000_000L,
            trafficLightUpdatedElapMs = 50_000L
        )
        // After 75s parked while bound: nav stays active, stale traffic light expires cleanly
        assertTrue(snap.isNavFresh(nowWallMs = 1_075_000L, nowElapMs = 125_000L, amapBound = true))
        assertFalse(snap.isTrafficLightFresh(nowWallMs = 1_075_000L, nowElapMs = 125_000L))
        // After 35s while unbound (AMap dead): expires cleanly
        assertFalse(snap.isNavFresh(nowWallMs = 1_035_000L, nowElapMs = 85_000L, amapBound = false))

        // Road-test takeoff regression: stopped in AMap nav (amapSpeed=0, stale 4s),
        // then driver accelerates on live GPS (7.0 m/s = 25.2 km/h, heading 92 deg, moved 12m).
        val stab = MapMotionStabilizer()
        val parked = stab.update(
            nowElapMs = 10_000L,
            navActive = true,
            amapLat = 22.97600,
            amapLon = 113.71900,
            amapHeadingDeg = 10.0,
            amapSpeedKph = 0.0,
            amapLocAgeMs = 500L,
            gpsLat = 22.97600,
            gpsLon = 113.71900,
            gpsAccM = 8.0,
            gpsSpeedMps = 0.0,
            gpsBearingDeg = 10.0,
            gpsAgeMs = 500L,
            fallbackLat = Double.NaN,
            fallbackLon = Double.NaN,
            fallbackAccM = Double.NaN,
            fallbackAgeMs = Long.MAX_VALUE,
            hasCompass = false,
            compassDeg = 0.0
        )
        assertEquals(PoseSource.AMAP_NAV, parked.source)
        assertEquals(0.0, parked.speedKph, 0.1)

        // 4s later: AMap still stalled at 0 km/h on old stop point, live GPS accelerates east
        val takeoff = stab.update(
            nowElapMs = 14_000L,
            navActive = true,
            amapLat = 22.97600,
            amapLon = 113.71900,
            amapHeadingDeg = 10.0,
            amapSpeedKph = 0.0,
            amapLocAgeMs = 4_500L,
            gpsLat = 22.97600,
            gpsLon = 113.71912, // ~12m east (inside old stationary deadband!)
            gpsAccM = 8.0,
            gpsSpeedMps = 7.0,  // 25.2 km/h
            gpsBearingDeg = 92.0,
            gpsAgeMs = 400L,
            fallbackLat = Double.NaN,
            fallbackLon = Double.NaN,
            fallbackAccM = Double.NaN,
            fallbackAgeMs = Long.MAX_VALUE,
            hasCompass = false,
            compassDeg = 0.0
        )
        assertEquals(PoseSource.GPS_LIVE, takeoff.source)
        assertEquals(25.2, takeoff.speedKph, 0.2)
        assertEquals(113.71912, takeoff.lon, 1e-6)
        assertTrue("Expected heading to turn toward 92 deg, got ${takeoff.headingDeg}", takeoff.headingDeg > 45.0)
    }

    @Test
    fun routeProgressTrimsDrivenTrackBuilds24SlotAmapTbarAndDisambiguatesUTurn() {
        // Straight north route (3 x 200m clear/slow/jam) then U-turn south (200m severe jam) 15m east
        val baseLat = 22.9000
        val baseLon = 113.6700
        val dLat200 = 200.0 / 111_320.0
        val dLon15 = 15.0 / (111_320.0 * kotlin.math.cos(Math.toRadians(baseLat)))
        val route = listOf(
            RoadSegment(baseLat, baseLon, baseLat + dLat200, baseLon, LiveMapFrameEncoder.ROAD_CLASS_ROUTE_CLEAR, 1),
            RoadSegment(baseLat + dLat200, baseLon, baseLat + 2 * dLat200, baseLon, LiveMapFrameEncoder.ROAD_CLASS_ROUTE_SLOW, 2),
            RoadSegment(baseLat + 2 * dLat200, baseLon, baseLat + 3 * dLat200, baseLon, LiveMapFrameEncoder.ROAD_CLASS_ROUTE_JAM, 3),
            RoadSegment(baseLat + 3 * dLat200, baseLon + dLon15, baseLat + 2 * dLat200, baseLon + dLon15, LiveMapFrameEncoder.ROAD_CLASS_ROUTE_JAM, 4),
            RoadSegment(baseLat + 2 * dLat200, baseLon + dLon15, baseLat + dLat200, baseLon + dLon15, LiveMapFrameEncoder.ROAD_CLASS_ROUTE_CLEAR, 1)
        )

        // 1. Vehicle halfway through segment 1 (300m driven, 700m remaining) heading North (0 deg):
        //    Segment 0 (0..200m) MUST be completely removed, segment 1 sliced at 300m,
        //    and U-turn southbound lane 15m east MUST NOT hijack snap!
        val carLat = baseLat + 1.5 * dLat200
        val res = AmapAidlBridge.analyzeRouteProgress(
            routeSegments = route,
            latWgs84 = carLat,
            lonWgs84 = baseLon,
            headingDeg = 0.0,
            remainMeters = 700L
        )
        assertTrue(res.snappedOnRoute)
        assertEquals(4, res.remainingSegments.size)
        // First remaining segment starts right at the vehicle's projected latitude (not behind!)
        assertEquals(carLat, res.remainingSegments[0].lat1, 1e-6)
        assertEquals(baseLat + 2 * dLat200, res.remainingSegments[0].lat2, 1e-6)
        // Total meters covers full 1000m route
        assertTrue("Expected totalMeters ~1000m, got ${res.totalMeters}", res.totalMeters in 960L..1040L)
        // 24-slot remaining tbar: 100m slow('2') + 200m jam('3') + 200m severe('4') + 200m clear('1')
        assertEquals(24, res.tbar.length)
        assertEquals('2', res.tbar[0])
        assertTrue("Expected jam '3' in middle-front of tbar: ${res.tbar}", res.tbar.contains('3'))
        assertTrue("Expected severe '4' in middle-back of tbar: ${res.tbar}", res.tbar.contains('4'))
        assertEquals('1', res.tbar[23])

        // 2. Same coordinates while returning Southbound (180 deg) on opposite side with 200m remaining:
        val ret = AmapAidlBridge.analyzeRouteProgress(
            routeSegments = route,
            latWgs84 = baseLat + 1.5 * dLat200,
            lonWgs84 = baseLon + dLon15,
            headingDeg = 180.0,
            remainMeters = 100L
        )
        assertTrue(ret.snappedOnRoute)
        assertEquals(1, ret.remainingSegments.size)
        assertEquals(baseLat + 1.5 * dLat200, ret.remainingSegments[0].lat1, 1e-6)
        assertEquals("111111111111111111111111", ret.tbar)

        // 3. Verify total_m and 24-char tbar survive 500-byte FFE1 JSON budget even with 6 lanes
        val js = org.json.JSONObject().apply {
            put("v", 2); put("ts", 1796970000000L); put("clock", "09:00")
            put("amap_connected", 1); put("status", "高德导航中"); put("nav_active", 1)
            put("arrived", 0); put("theme_mode", "dark"); put("ui_layout", "roadmap"); put("bright", 90)
            put("road", "东莞大道"); put("next_road", "鸿福路")
            put("act", 3); put("next_m", 120); put("dist_m", 700); put("total_m", 1000)
            put("tbar", res.tbar)
            put("time_s", 180); put("eta", "09:03"); put("spd", 42.0); put("lights", 3)
            put("spd_limit", 60); put("spd_limit_d", 80); put("cam_n", 1); put("cam_d", 150)
            put("tl_s", 18); put("tl_status", 2)
            put("lane_n", 6)
            put("lane_arrow", org.json.JSONArray(listOf(1, 0, 0, 0, 2, 2)))
            put("lane_opt", org.json.JSONArray(listOf(1, 0, 0, 0, 0, 0)))
            put("lane_rec_dir", org.json.JSONArray(listOf(2, 0, 0, 0, 0, 0)))
            put("lane_cur", 0); put("osm_sig_d", 100); put("osm_sig_ttl_ms", 3000)
            put("lat", carLat); put("lon", baseLon); put("hdg", 0.0)
        }
        val fitted = RoundCastService.fitJsonToBudget(js, 500)
        assertTrue(fitted.toByteArray(Charsets.UTF_8).size <= 500)
        val parsed = org.json.JSONObject(fitted)
        assertEquals(1000, parsed.getInt("total_m"))
        assertEquals(res.tbar, parsed.getString("tbar"))
    }

    @Test
    fun receiverPageWireMappingAndNavStyleSurviveJsonBudget() {
        assertEquals(ReceiverPage.HOME, ReceiverPage.fromWire("home"))
        assertEquals(ReceiverPage.HOME, ReceiverPage.fromWire("classic_clock"))
        assertEquals(ReceiverPage.NAV_MAP, ReceiverPage.fromWire("roadmap"))
        assertEquals(ReceiverPage.CLASSIC, ReceiverPage.fromWire("classic"))
        assertEquals(ReceiverPage.CLASSIC, ReceiverPage.fromWire("classic_nav"))
        assertEquals(ReceiverPage.CRUISE, ReceiverPage.fromWire("classic_cruise"))
        assertEquals(ReceiverPage.CRUISE, ReceiverPage.fromWire("cruise"))
        assertEquals(ScreenLayoutMode.CLASSIC, ScreenLayoutMode.fromWire("classic"))
        assertEquals(ScreenLayoutMode.CLASSIC, ScreenLayoutMode.fromWire("classic_nav"))
        assertEquals(ScreenLayoutMode.LIVEMAP, ScreenLayoutMode.fromWire("roadmap"))

        val js = org.json.JSONObject().apply {
            put("v", 2); put("ts", 1796970000000L); put("clock", "12:04")
            put("amap_connected", 1); put("status", "高德导航中"); put("nav_active", 1)
            put("arrived", 0); put("theme_mode", "dark"); put("theme_rev", 2)
            put("nav_style", "classic_nav"); put("ui_layout", "classic_nav"); put("layout_rev", 5)
            put("bright", 100); put("bright_rev", 1)
            put("road", "环莞快速路"); put("next_road", "松山湖大道")
            put("act", 2); put("next_m", 260); put("dist_m", 3800); put("total_m", 10000)
            put("tbar", "111111111111222111111111")
            put("time_s", 420); put("eta", "12:04"); put("spd", 48.0); put("lights", 4)
            put("spd_limit", 60); put("spd_limit_d", 100); put("cam_n", 1); put("cam_d", 200)
            put("tl_s", 18); put("tl_status", 4)
            put("lane_n", 6)
            put("lane_arrow", org.json.JSONArray(listOf(1, 0, 0, 0, 2, 2)))
            put("lane_opt", org.json.JSONArray(listOf(1, 0, 0, 0, 0, 0)))
            put("lane_rec_dir", org.json.JSONArray(listOf(2, 0, 0, 0, 0, 0)))
            put("lane_cur", 0); put("osm_sig_d", 120); put("osm_sig_ttl_ms", 3000)
            put("lat", 22.905498); put("lon", 113.664810); put("hdg", 90.0)
        }
        val fitted = RoundCastService.fitJsonToBudget(js, 500)
        assertTrue(fitted.toByteArray(Charsets.UTF_8).size <= 500)
        val parsed = org.json.JSONObject(fitted)
        assertEquals("classic_nav", parsed.getString("nav_style"))
        assertEquals("classic_nav", parsed.getString("ui_layout"))
        assertEquals(5, parsed.getInt("layout_rev"))
        assertEquals(10000, parsed.getInt("total_m"))
        assertEquals("111111111111222111111111", parsed.getString("tbar"))
    }

    @Test
    fun liveMapEncoderPacksStepDeltaHeaderAndWideLookaheadGeometry() {
        val segs = listOf(LiveMapScreenSegment(180, -90, 180, 440, 4))
        val pkt = LiveMapFrameEncoder.encodePacket(
            segments = segs,
            signals = emptyList(),
            speedKph = 72.0,
            ppm = 0.62,
            headingDeg = 45.0,
            zoomX100 = 100,
            stepRightDm = -15,
            stepFwdDm = 240,
            hasStepDelta = true
        )
        val bb = ByteBuffer.wrap(pkt).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0x05.toByte(), bb.get(5)) // LAST | HAS_STEP_DELTA
        assertEquals(-15, bb.getShort(18).toInt())
        assertEquals(240, bb.getShort(20).toInt())
        assertEquals(-90, bb.getShort(24 + 2).toInt())
        assertEquals(440, bb.getShort(24 + 6).toInt())
    }

    @Test
    fun liveMapEncoderCustomCityRadiusScalesSmoothlyForCityAndHighway() {
        // Legacy default 245m preserves exact 0.72 -> 0.42 px/m curve
        assertEquals(0.72, LiveMapFrameEncoder.pixelsPerMeter(30.0, 245), 1e-4)
        assertEquals(0.42, LiveMapFrameEncoder.pixelsPerMeter(120.0, 245), 1e-4)

        // New user-configurable 150m default -> ~1.174 px/m city, ~0.685 px/m highway
        val city150 = LiveMapFrameEncoder.pixelsPerMeter(40.0, 150)
        val mid150 = LiveMapFrameEncoder.pixelsPerMeter(85.0, 150)
        val hwy150 = LiveMapFrameEncoder.pixelsPerMeter(120.0, 150)
        assertEquals(176.1 / 150.0, city150, 1e-4)
        assertTrue("Highway ppm should zoom out from city ppm", hwy150 < mid150 && mid150 < city150)
        assertEquals(city150 * (0.42 / 0.72), hwy150, 1e-4)

        // Out-of-bounds radius clamps cleanly into [80, 360]
        assertEquals(LiveMapFrameEncoder.pixelsPerMeter(0.0, 80), LiveMapFrameEncoder.pixelsPerMeter(0.0, 20), 1e-6)
        assertEquals(LiveMapFrameEncoder.pixelsPerMeter(0.0, 360), LiveMapFrameEncoder.pixelsPerMeter(0.0, 900), 1e-6)
        assertEquals(257, RoundCastSettings(mapViewRadiusM = 150).highwayViewRadiusM())
    }

    @Test
    fun amapSpeedLimitParsesType21ActionKeyAndSurvivesSameLimitRoadTransitionsAndZeroBlips() {
        fun wrapDatas(vararg items: org.json.JSONObject): String {
            val arr = org.json.JSONArray()
            items.forEach { arr.put(it) }
            return org.json.JSONObject().put("datas", arr.toString()).toString()
        }

        // 1) Real AMap type=21 uses actionKey/actionValue: facility[0] has maxSpeed=0, facility[1] has maxSpeed=80,
        //    cameraExtData has speed=[60] and distance=320m
        val t21Info = org.json.JSONArray().apply {
            put(org.json.JSONObject().put("actionKey", "speed_limit").put(
                "actionValue",
                org.json.JSONObject().put("roadFacility", org.json.JSONArray().apply {
                    put(org.json.JSONObject().put("maxSpeed", 0).put("distance", 90))
                    put(org.json.JSONObject().put("maxSpeed", 80).put("distance", 210))
                }).toString()
            ))
            put(org.json.JSONObject().put("actionKey", "camera").put(
                "actionValue",
                org.json.JSONObject().put("cameraExtData", org.json.JSONArray().apply {
                    put(org.json.JSONObject().put("distance", 320).put("speed", org.json.JSONArray(listOf(60))))
                }).toString()
            ))
            put(org.json.JSONObject().put("actionKey", "next_lane").put(
                "actionValue",
                org.json.JSONObject().put("laneCount", 2).put("frontLane", org.json.JSONArray(listOf(0, 3))).toString()
            ))
        }
        val frame1 = wrapDatas(
            org.json.JSONObject().put("type", 4).put("data", org.json.JSONObject()
                .put("curRouteName", "环莞快速路").put("nextRouteName", "东莞大道")
                .put("routeRemainDist", 5000).put("routeRemainTime", 360).put("curManeuverID", 9)),
            org.json.JSONObject().put("type", 21).put("data", org.json.JSONObject()
                .put("reportNaviData", org.json.JSONObject().put("navi_structured_info", t21Info.toString())))
        )
        val s1 = AmapAidlBridge.parsePayloadForTest(AmapNavSnapshot(), frame1, 100_000L, 10_000L)
        assertEquals(80, s1.speedLimitKph)
        assertEquals(210L, s1.speedLimitDistM)
        assertEquals(60, s1.cameraSpeedLimitKph)
        assertEquals(1, s1.cameraCount)
        assertEquals(320L, s1.cameraDistM)
        assertEquals(2, s1.laneArrows.size)

        // 2) type=27 posted road limit 60 takes priority; transient type=27 maxSpeed=0 within 20s must NOT wipe it
        val frame2 = wrapDatas(
            org.json.JSONObject().put("type", 27).put("data", org.json.JSONObject().put("maxSpeed", 60).put("minSpeed", 0))
        )
        val s2 = AmapAidlBridge.parsePayloadForTest(s1, frame2, 102_000L, 12_000L)
        assertEquals(60, s2.speedLimitKph)
        assertEquals(60, s2.roadSpeedLimitKph)

        val frame2ZeroBlip = wrapDatas(
            org.json.JSONObject().put("type", 27).put("data", org.json.JSONObject().put("maxSpeed", 0).put("minSpeed", 0))
        )
        val s2Blip = AmapAidlBridge.parsePayloadForTest(s2, frame2ZeroBlip, 106_000L, 16_000L)
        assertEquals("Brief intersection maxSpeed=0 must not erase posted road limit", 60, s2Blip.speedLimitKph)

        // 3) Transitioning onto a new road keeps 60 smoothly while flagging cmd=5 refresh (not instantly blank!)
        val frame3NewRoad = wrapDatas(
            org.json.JSONObject().put("type", 4).put("data", org.json.JSONObject()
                .put("curRouteName", "东莞大道").put("nextRouteName", "鸿福路")
                .put("routeRemainDist", 4200).put("routeRemainTime", 310).put("curManeuverID", 2))
        )
        val s3 = AmapAidlBridge.parsePayloadForTest(s2Blip, frame3NewRoad, 110_000L, 20_000L)
        assertEquals(60, s3.speedLimitKph)
        assertTrue("Significant road change should request debounced cmd=5 refresh", s3.roadLimitRefreshPending)
        assertEquals(
            AmapPollAction.CMD_STATUS_5,
            AmapPollPolicy.decide(
                nowElapMs = 20_000L,
                authObtainedElapMs = 1_000L,
                lastCallbackElapMs = 20_000L,
                lastCmd5ElapMs = 5_000L,
                lastCmd7ElapMs = 5_000L,
                navActive = true,
                hasRouteSegments = true,
                initialStatusPending = false,
                roadLimitCmd5Pending = s3.roadLimitRefreshPending
            )
        )

        // 4) If cmd=5 on the new road explicitly reports type=27 maxSpeed=0, road limit clears and falls back cleanly
        //    to fresh facility/camera limit (or -1 once expired, never stuck at old highway limit)
        val s4 = AmapAidlBridge.parsePayloadForTest(s3, frame2ZeroBlip, 112_000L, 22_000L)
        assertEquals(-1, s4.roadSpeedLimitKph)
        assertFalse(s4.roadLimitRefreshPending)
        assertEquals("Should gracefully fall back to fresh type=21 speed_limit facility", 80, s4.speedLimitKph)
        assertEquals("After facility/camera expire, no stale limit remains", -1, s4.effectiveSpeedLimit(90_000L).first)
    }

    @Test
    fun cruiseSpeedLimitRespectsFreshnessAndJsonBudgetPreservesOverspeedFields() {
        val snap = AmapNavSnapshot(
            roadSpeedLimitKph = 60,
            roadSpeedLimitElapMs = 10_000L,
            facilitySpeedLimitKph = 80,
            facilitySpeedLimitDistM = 180L,
            facilitySpeedLimitElapMs = 20_000L,
            cameraSpeedLimitKph = 50,
            cameraSpeedLimitDistM = 240L,
            cameraSpeedLimitElapMs = 30_000L
        )
        // Fresh road limit wins during cruise within 45s
        assertEquals(60 to 0L, snap.effectiveCruiseSpeedLimit(50_000L))
        // After road limit expires (>45s), falls back to fresh facility limit
        assertEquals(80 to 180L, snap.effectiveCruiseSpeedLimit(60_000L))
        // After road & facility expire, falls back to fresh camera limit if within 25s
        val camSnap = snap.copy(cameraSpeedLimitElapMs = 50_000L)
        assertEquals(50 to 240L, camSnap.effectiveCruiseSpeedLimit(70_000L))
        // Once all expire, returns -1
        assertEquals(-1 to -1L, camSnap.effectiveCruiseSpeedLimit(90_000L))

        // Full nav + cruise overspeed JSON payload stays <=500 UTF-8 bytes and retains all speed/limit fields
        val js = org.json.JSONObject().apply {
            put("v", 2); put("ts", 1797054400000L); put("clock", "14:20"); put("amap_connected", 1)
            put("status", "高德导航中"); put("nav_active", 1); put("arrived", 0)
            put("theme_mode", "dark"); put("theme_rev", 3); put("nav_style", "roadmap")
            put("ui_layout", "roadmap"); put("layout_rev", 5); put("bright", 100); put("bright_rev", 2)
            put("road", "环莞快速路主道北"); put("next_road", "松山湖大道南段"); put("act", 2)
            put("next_m", 320); put("dist_m", 8420); put("total_m", 12500); put("tbar", "1112231111221111")
            put("time_s", 640); put("eta", "14:31"); put("spd", 69.0); put("lights", 7)
            put("spd_limit", 60); put("spd_limit_d", 0); put("cam_n", 1); put("cam_d", 240)
            put("tl_s", 18); put("tl_status", 2)
            put("lane_n", 4); put("lane_arrow", org.json.JSONArray(listOf(0, 0, 1, 2)))
            put("lane_opt", org.json.JSONArray(listOf(0, 1, 1, 0)))
            put("lane_rec_dir", org.json.JSONArray(listOf(0, 1, 2, 0))); put("lane_cur", 1)
            put("cr_spd", 690); put("cr_ttl_ms", 3000); put("cr_lim", 60); put("cr_lim_ttl_ms", 5000)
            put("cr_cam", 240); put("cr_cam_ttl", 5000)
            put("osm_sig_d", 145); put("osm_sig_ttl_ms", 3000)
            put("lat", 22.905512); put("lon", 113.665012); put("hdg", 124.5)
        }
        val wire = RoundCastService.fitJsonToBudget(js, 500)
        assertTrue("Wire JSON must fit <= 500 bytes, got ${wire.toByteArray(Charsets.UTF_8).size}", wire.toByteArray(Charsets.UTF_8).size <= 500)
        val parsed = org.json.JSONObject(wire)
        assertEquals(69.0, parsed.getDouble("spd"), 1e-6)
        assertEquals(60, parsed.getInt("spd_limit"))
        assertEquals(690, parsed.getInt("cr_spd"))
        assertEquals(3000, parsed.getInt("cr_ttl_ms"))
        assertEquals(60, parsed.getInt("cr_lim"))
        assertEquals(5000, parsed.getInt("cr_lim_ttl_ms"))
    }

    @Test
    fun idlePollAvoidsCmd5SpamAndCmd7UsesExponentialBackoff() {
        val t0 = 100_000L
        // Idle (not navigating): after initialStatusPending is false, never spam cmd=5 even after 60s silence
        assertEquals(
            AmapPollAction.NONE,
            AmapPollPolicy.decide(
                nowElapMs = t0 + 60_000L,
                authObtainedElapMs = t0,
                lastCallbackElapMs = t0,
                lastCmd5ElapMs = t0,
                lastCmd7ElapMs = 0L,
                navActive = false,
                hasRouteSegments = false,
                initialStatusPending = false
            )
        )
        // Missing route track during active nav: cmd=7 backs off 10s -> 20s -> 40s -> 60s
        assertEquals(10_000L, AmapPollPolicy.cmd7BackoffMs(0))
        assertEquals(20_000L, AmapPollPolicy.cmd7BackoffMs(1))
        assertEquals(40_000L, AmapPollPolicy.cmd7BackoffMs(2))
        assertEquals(60_000L, AmapPollPolicy.cmd7BackoffMs(3))
        assertEquals(
            AmapPollAction.NONE,
            AmapPollPolicy.decide(
                nowElapMs = t0 + 15_000L,
                authObtainedElapMs = t0,
                lastCallbackElapMs = t0 + 14_000L,
                lastCmd5ElapMs = t0,
                lastCmd7ElapMs = t0,
                navActive = true,
                hasRouteSegments = false,
                initialStatusPending = false,
                cmd7RetryCount = 1
            )
        )
        assertEquals(
            AmapPollAction.CMD_ROUTE_7,
            AmapPollPolicy.decide(
                nowElapMs = t0 + 21_000L,
                authObtainedElapMs = t0,
                lastCallbackElapMs = t0 + 20_000L,
                lastCmd5ElapMs = t0,
                lastCmd7ElapMs = t0,
                navActive = true,
                hasRouteSegments = false,
                initialStatusPending = false,
                cmd7RetryCount = 1
            )
        )
    }

    @Test
    fun sameRoadFacilityLimitPersistsPast45sAndCameraWithoutDistanceStillProvidesLimit() {
        fun wrapDatas(vararg items: org.json.JSONObject): String {
            val arr = org.json.JSONArray()
            items.forEach { arr.put(it) }
            return org.json.JSONObject().put("datas", arr.toString()).toString()
        }
        val t21 = org.json.JSONArray().apply {
            put(org.json.JSONObject().put("actionKey", "speed_limit").put(
                "actionValue",
                org.json.JSONObject().put("roadFacility", org.json.JSONArray().apply {
                    put(org.json.JSONObject().put("maxSpeed", 60).put("distance", 150))
                }).toString()
            ))
        }
        val f1 = wrapDatas(
            org.json.JSONObject().put("type", 4).put("data", org.json.JSONObject()
                .put("curRouteName", "家具大道").put("nextRouteName", "港口大道")
                .put("routeRemainDist", 4000).put("routeRemainTime", 300).put("curManeuverID", 2)),
            org.json.JSONObject().put("type", 21).put("data", org.json.JSONObject()
                .put("reportNaviData", org.json.JSONObject().put("navi_structured_info", t21.toString())))
        )
        val s1 = AmapAidlBridge.parsePayloadForTest(AmapNavSnapshot(), f1, 100_000L, 10_000L)
        assertEquals(60, s1.speedLimitKph)
        assertEquals("facility", s1.speedLimitSource)
        // Still on 家具大道 90s later -> facility limit stays active (no 45s disappearance!)
        assertEquals(60, s1.effectiveSpeedLimit(100_000L).first)

        // Camera speed limit without explicit distance field still works
        val t21Cam = org.json.JSONArray().apply {
            put(org.json.JSONObject().put("actionKey", "camera").put(
                "actionValue",
                org.json.JSONObject().put("cameraExtData", org.json.JSONArray().apply {
                    put(org.json.JSONObject().put("speed", org.json.JSONArray(listOf(80))))
                }).toString()
            ))
        }
        val f2 = wrapDatas(
            org.json.JSONObject().put("type", 4).put("data", org.json.JSONObject()
                .put("curRouteName", "港口大道").put("nextRouteName", "莞太路")
                .put("routeRemainDist", 2000).put("routeRemainTime", 150).put("curManeuverID", 3)),
            org.json.JSONObject().put("type", 21).put("data", org.json.JSONObject()
                .put("reportNaviData", org.json.JSONObject().put("navi_structured_info", t21Cam.toString())))
        )
        val s2 = AmapAidlBridge.parsePayloadForTest(AmapNavSnapshot(), f2, 120_000L, 20_000L)
        assertEquals(80, s2.speedLimitKph)
        assertEquals("camera", s2.speedLimitSource)
    }

    @Test
    fun subCameraExtAndType8TtsAndUnnamedToNamedRoadRefreshWorkEndToEnd() {
        fun wrapDatas(vararg items: org.json.JSONObject): String {
            val arr = org.json.JSONArray()
            items.forEach { arr.put(it) }
            return org.json.JSONObject().put("datas", arr.toString()).toString()
        }

        // 1) Chinese + Arabic TTS speed-limit extractor
        assertEquals(60, AmapAidlBridge.extractSpeedLimitFromTtsText("一百米处,有不礼让行人和限速六十拍照,"))
        assertEquals(120, AmapAidlBridge.extractSpeedLimitFromTtsText("前方限速一百二"))
        assertEquals(120, AmapAidlBridge.extractSpeedLimitFromTtsText("前方限速一百二十"))
        assertEquals(110, AmapAidlBridge.extractSpeedLimitFromTtsText("限速一百一"))
        assertEquals(100, AmapAidlBridge.extractSpeedLimitFromTtsText("当前道路限速一百"))
        assertEquals(80, AmapAidlBridge.extractSpeedLimitFromTtsText("前方限速80公里"))
        assertEquals(70, AmapAidlBridge.extractSpeedLimitFromTtsText("限速拍照,限速七十"))
        assertEquals(45, AmapAidlBridge.extractSpeedLimitFromTtsText("限速四十五"))
        assertEquals(-1, AmapAidlBridge.extractSpeedLimitFromTtsText("前方解除限速"))
        assertEquals(-1, AmapAidlBridge.extractSpeedLimitFromTtsText("一百米处有摄像头"))

        // 2) Real AMap type=21 nested cameraExtData[].subCameraExt[].speed=[70]
        val t21Nested = org.json.JSONArray().apply {
            put(org.json.JSONObject().put("actionKey", "camera").put(
                "actionValue",
                org.json.JSONObject().put("cameraExtData", org.json.JSONArray().apply {
                    put(org.json.JSONObject().put("distance", 650).put("subCameraExt", org.json.JSONArray().apply {
                        put(org.json.JSONObject().put("type", 17).put("speed", org.json.JSONArray(listOf(0))))
                        put(org.json.JSONObject().put("type", 4).put("speed", org.json.JSONArray(listOf(70))))
                    }))
                }).toString()
            ))
        }
        val f1 = wrapDatas(
            org.json.JSONObject().put("type", 4).put("data", org.json.JSONObject()
                .put("curRouteName", "无名道路").put("nextRouteName", "厚沙路")
                .put("routeRemainDist", 8000).put("routeRemainTime", 600).put("curManeuverID", 3)),
            org.json.JSONObject().put("type", 21).put("data", org.json.JSONObject()
                .put("reportNaviData", org.json.JSONObject().put("navi_structured_info", t21Nested.toString())))
        )
        val s1 = AmapAidlBridge.parsePayloadForTest(AmapNavSnapshot(), f1, 100_000L, 10_000L)
        assertEquals(70, s1.speedLimitKph)
        assertEquals("camera", s1.speedLimitSource)

        // 3) Leaving "无名道路" onto named road "厚沙路" MUST trigger roadLimitRefreshPending
        assertTrue(AmapAidlBridge.isSignificantRoadTransition("无名道路", "厚沙路"))
        assertFalse(AmapAidlBridge.isSignificantRoadTransition("", "厚沙路"))
        val f2 = wrapDatas(
            org.json.JSONObject().put("type", 4).put("data", org.json.JSONObject()
                .put("curRouteName", "厚沙路").put("nextRouteName", "双岗桥")
                .put("routeRemainDist", 7800).put("routeRemainTime", 580).put("curManeuverID", 9))
        )
        val s2 = AmapAidlBridge.parsePayloadForTest(s1, f2, 104_000L, 14_000L)
        assertTrue("Leaving 无名道路 onto named road must refresh cmd=5", s2.roadLimitRefreshPending)

        // 4) Newer type=8 TTS "限速六十拍照" overrides older 40 km/h facility limit on same road
        val f3Fac = wrapDatas(
            org.json.JSONObject().put("type", 21).put("data", org.json.JSONObject()
                .put("reportNaviData", org.json.JSONObject().put("navi_structured_info",
                    org.json.JSONArray().put(org.json.JSONObject().put("actionKey", "speed_limit").put(
                        "actionValue",
                        org.json.JSONObject().put("roadFacility", org.json.JSONArray().put(
                            org.json.JSONObject().put("distance", 103).put("maxSpeed", 40)
                        )).toString()
                    )).toString()
                )))
        )
        val s3 = AmapAidlBridge.parsePayloadForTest(s2, f3Fac, 110_000L, 20_000L)
        assertEquals(40, s3.speedLimitKph)
        val f4Tts = wrapDatas(
            org.json.JSONObject().put("type", 8).put("data", org.json.JSONObject()
                .put("text", "一百米处,有不礼让行人和限速六十拍照,").put("ringType", 0))
        )
        val s4 = AmapAidlBridge.parsePayloadForTest(s3, f4Tts, 113_000L, 23_000L)
        assertEquals(60, s4.speedLimitKph)
        assertEquals("camera", s4.speedLimitSource)

        // 5) Gentle active-nav cmd=5 refresh: 30s when no speed limit, 60s when facility-only, NONE when idle
        assertEquals(
            AmapPollAction.CMD_STATUS_5,
            AmapPollPolicy.decide(
                nowElapMs = 135_000L, authObtainedElapMs = 1_000L, lastCallbackElapMs = 134_000L,
                lastCmd5ElapMs = 100_000L, lastCmd7ElapMs = 100_000L,
                navActive = true, hasRouteSegments = true, initialStatusPending = false,
                hasSpeedLimit = false, hasRoadSpeedLimit = false
            )
        )
        assertEquals(
            AmapPollAction.CMD_STATUS_5,
            AmapPollPolicy.decide(
                nowElapMs = 165_000L, authObtainedElapMs = 1_000L, lastCallbackElapMs = 164_000L,
                lastCmd5ElapMs = 100_000L, lastCmd7ElapMs = 100_000L,
                navActive = true, hasRouteSegments = true, initialStatusPending = false,
                hasSpeedLimit = true, hasRoadSpeedLimit = false
            )
        )
        assertEquals(
            AmapPollAction.NONE,
            AmapPollPolicy.decide(
                nowElapMs = 200_000L, authObtainedElapMs = 1_000L, lastCallbackElapMs = 100_000L,
                lastCmd5ElapMs = 100_000L, lastCmd7ElapMs = 100_000L,
                navActive = false, hasRouteSegments = false, initialStatusPending = false,
                hasSpeedLimit = false, hasRoadSpeedLimit = false
            )
        )
    }

    @Test
    fun liveMapStepDeltaAndZoomSmootherAndPoseHysteresisPreventRoadRubberBanding() {
        // 1) Normal same-source forward advance produces exact positive stepFwdDm
        val lat0 = 22.905000
        val lon0 = 113.665000
        val lat1 = lat0 + 14.0 / 111_320.0 // 14m north
        val okStep = RoundCastService.computeStepDelta(
            prevLat = lat0, prevLon = lon0, prevSource = PoseSource.AMAP_NAV, prevElapMs = 10_000L,
            lat = lat1, lon = lon0, source = PoseSource.AMAP_NAV, headingDeg = 0.0, nowElapMs = 11_000L
        )
        assertTrue(okStep.hasStepDelta)
        assertEquals(140, okStep.stepFwdDm)
        assertEquals(0, okStep.stepRightDm)

        // 2) Zero-displacement refresh (same coords on lamp/route/keepalive packet) -> hasStepDelta=false, samePosRefresh=true
        val zeroStep = RoundCastService.computeStepDelta(
            prevLat = lat1, prevLon = lon0, prevSource = PoseSource.AMAP_NAV, prevElapMs = 11_000L,
            lat = lat1, lon = lon0, source = PoseSource.AMAP_NAV, headingDeg = 0.0, nowElapMs = 11_350L
        )
        assertFalse("Zero-displacement refresh must not inject step=0 into receiver glide", zeroStep.hasStepDelta)
        assertTrue("Zero-displacement same-source refresh must flag samePosRefresh", zeroStep.samePosRefresh)
        val samePosPkt = LiveMapFrameEncoder.encodePacket(
            segments = listOf(LiveMapScreenSegment(180, 100, 180, 260, 2)),
            signals = emptyList(),
            speedKph = 48.0,
            ppm = 1.17,
            headingDeg = 90.0,
            samePosRefresh = true
        )
        assertEquals(0x09.toByte(), samePosPkt[5])

        // 3) Cross-source jump (AMAP_NAV -> GPS_LIVE) -> hasStepDelta=false
        val crossSrc = RoundCastService.computeStepDelta(
            prevLat = lat0, prevLon = lon0, prevSource = PoseSource.AMAP_NAV, prevElapMs = 10_000L,
            lat = lat1, lon = lon0, source = PoseSource.GPS_LIVE, headingDeg = 0.0, nowElapMs = 11_000L
        )
        assertFalse("Cross-source jump must not emit stepDelta", crossSrc.hasStepDelta)

        // 4) Backward coordinate glitch (>1.5m backwards) -> hasStepDelta=false
        val backStep = RoundCastService.computeStepDelta(
            prevLat = lat1, prevLon = lon0, prevSource = PoseSource.AMAP_NAV, prevElapMs = 10_000L,
            lat = lat0, lon = lon0, source = PoseSource.AMAP_NAV, headingDeg = 0.0, nowElapMs = 11_000L
        )
        assertFalse("Backward coordinate glitch must not pull map backwards", backStep.hasStepDelta)

        // 5) ZoomSpeedSmoother absorbs 50<->60 km/h throttle jitter with zero ppm oscillation
        val smoother = RoundCastService.Companion.ZoomSpeedSmoother()
        val z0 = smoother.update(50.0, 10_000L, 100, 150)
        val p0 = LiveMapFrameEncoder.pixelsPerMeter(z0, 150)
        val z1 = smoother.update(60.0, 11_000L, 100, 150)
        val z2 = smoother.update(52.0, 12_000L, 100, 150)
        val z3 = smoother.update(58.0, 13_000L, 100, 150)
        assertEquals(p0, LiveMapFrameEncoder.pixelsPerMeter(z1, 150), 1e-6)
        assertEquals(p0, LiveMapFrameEncoder.pixelsPerMeter(z2, 150), 1e-6)
        assertEquals(p0, LiveMapFrameEncoder.pixelsPerMeter(z3, 150), 1e-6)
        // Sustained highway speed (110 km/h for 10s) smoothly zooms out
        var zHwy = z3
        for (i in 1..10) {
            zHwy = smoother.update(110.0, 13_000L + i * 1_000L, 100, 150)
        }
        assertTrue("Sustained highway speed should zoom out smoothly",
            LiveMapFrameEncoder.pixelsPerMeter(zHwy, 150) < p0 * 0.85)

        // 6) MapMotionStabilizer resists brief 3s AMap lag while cruising (no AMAP_NAV <-> GPS_LIVE whipsaw)
        val stab = MapMotionStabilizer()
        val pA = stab.update(
            nowElapMs = 50_000L, navActive = true,
            amapLat = lat0, amapLon = lon0, amapHeadingDeg = 90.0, amapSpeedKph = 45.0, amapLocAgeMs = 500L,
            gpsLat = lat0 + 0.00012, gpsLon = lon0, gpsAccM = 10.0, gpsSpeedMps = 12.0, gpsBearingDeg = 90.0, gpsAgeMs = 200L,
            fallbackLat = Double.NaN, fallbackLon = Double.NaN, fallbackAccM = Double.NaN, fallbackAgeMs = Long.MAX_VALUE,
            hasCompass = false, compassDeg = 0.0
        )
        assertEquals(PoseSource.AMAP_NAV, pA.source)
        val pLag = stab.update(
            nowElapMs = 53_000L, navActive = true,
            amapLat = lat0, amapLon = lon0, amapHeadingDeg = 90.0, amapSpeedKph = 45.0, amapLocAgeMs = 3_000L,
            gpsLat = lat0 + 0.00020, gpsLon = lon0, gpsAccM = 10.0, gpsSpeedMps = 12.0, gpsBearingDeg = 90.0, gpsAgeMs = 200L,
            fallbackLat = Double.NaN, fallbackLon = Double.NaN, fallbackAccM = Double.NaN, fallbackAgeMs = Long.MAX_VALUE,
            hasCompass = false, compassDeg = 0.0
        )
        assertEquals("Brief 3s AMap lag while cruising must stay on AMAP_NAV without jumping to raw GPS",
            PoseSource.AMAP_NAV, pLag.source)
    }
}
