package com.roundmap.link175

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.GZIPInputStream
import javax.net.ssl.HttpsURLConnection

data class ProvinceMapItem(
    val id: String,
    val name: String,
    val bytes: Long,
    val sha256: String
)

data class ProvincialMapCatalog(
    val release: String,
    val date: String,
    val provinces: List<ProvinceMapItem>
)

data class SignalsReleaseMeta(
    val release: String,
    val date: String,
    val signalCount: Int,
    val recordCount: Int,
    val rawBytes: Long,
    val rawSha256: String,
    val gzBytes: Long,
    val gzSha256: String
)

data class DownloadedProvinceMap(
    val id: String,
    val name: String,
    val release: String,
    val bytes: Long,
    val sha256: String,
    val fileName: String,
    val tileCount: Int
)

/**
 * Pure-Kotlin reader for PCMAP001 zoom-14 provincial vector tile archives.
 *
 * Little-endian binary layout:
 *   Header (16B): "PCMAP001" (8B) + tileCount (int32) + zoom=14 (int32)
 *   Index (tileCount * 16B, sorted ascending by key):
 *     key = (xyzX << 14) | xyzY (int32) + length (int32) + offset (int64)
 *   Payload: raw/gzip MVT v2 .pbf tile bytes at exact offset.
 */
object PcmapArchiveReader {
    val MAGIC: ByteArray = "PCMAP001".toByteArray(StandardCharsets.US_ASCII)
    const val ZOOM = 14
    const val MAX_TILE_COORD = 1 shl ZOOM
    private const val MAX_TILE_BYTES = 2 * 1024 * 1024

    fun validateHeader(file: File): Int {
        if (!file.isFile || file.length() < 32L) throw IOException("离线地图文件不完整")
        RandomAccessFile(file, "r").use { raf ->
            val hdr = ByteArray(16)
            raf.readFully(hdr)
            val bb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
            val magic = ByteArray(8)
            bb.get(magic)
            val count = bb.int
            val zoom = bb.int
            if (!magic.contentEquals(MAGIC) || zoom != ZOOM || count <= 0) {
                throw IOException("不是有效的 PCMAP001 离线地图文件")
            }
            val minSize = 16L + count.toLong() * 16L
            if (file.length() < minSize) throw IOException("离线地图索引区损坏")
            return count
        }
    }

    fun readTile(file: File, xyzX: Int, xyzY: Int): ByteArray? {
        if (xyzX !in 0 until MAX_TILE_COORD || xyzY !in 0 until MAX_TILE_COORD) return null
        if (!file.isFile) return null
        val targetKey = (xyzX shl ZOOM) or xyzY
        return try {
            RandomAccessFile(file, "r").use { raf ->
                val fileLen = raf.length()
                if (fileLen < 32L) return null
                val hdr = ByteArray(16)
                raf.readFully(hdr)
                val hbb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
                val magic = ByteArray(8)
                hbb.get(magic)
                val count = hbb.int
                val zoom = hbb.int
                if (!magic.contentEquals(MAGIC) || zoom != ZOOM || count <= 0) return null
                val dataStart = 16L + count.toLong() * 16L
                if (fileLen < dataStart) return null

                val rec = ByteArray(16)
                val rbb = ByteBuffer.wrap(rec).order(ByteOrder.LITTLE_ENDIAN)
                var lo = 0
                var hi = count - 1
                while (lo <= hi) {
                    val mid = lo + ((hi - lo) ushr 1)
                    raf.seek(16L + mid.toLong() * 16L)
                    raf.readFully(rec)
                    rbb.clear()
                    val key = rbb.int
                    when {
                        key < targetKey -> lo = mid + 1
                        key > targetKey -> hi = mid - 1
                        else -> {
                            val len = rbb.int
                            val off = rbb.long
                            if (len <= 0 || len > MAX_TILE_BYTES || off < dataStart || off + len > fileLen) {
                                return null
                            }
                            val out = ByteArray(len)
                            raf.seek(off)
                            raf.readFully(out)
                            return out
                        }
                    }
                }
                null
            }
        } catch (_: Exception) {
            null
        }
    }
}

/**
 * Manages provincial .pcmap offline maps hosted on the user's own GitHub Releases
 * (`https://github.com/chenw0164-beep/roundmap-offline-maps`).
 */
class OfflinePcmapRepository(private val mapsDir: File) {

    companion object {
        const val REPO_SLUG = "chenw0164-beep/roundmap-offline-maps"
        const val CATALOG_URL =
            "https://github.com/$REPO_SLUG/releases/latest/download/province-maps.json"
        const val SIGNALS_META_URL =
            "https://github.com/$REPO_SLUG/releases/latest/download/signals-meta.json"
        private const val DOWNLOAD_BASE =
            "https://github.com/$REPO_SLUG/releases/download"
        private const val USER_AGENT = "RoundMap175-OfflineMaps/1"
        private const val MAX_CATALOG_BYTES = 128 * 1024
        private const val MAX_PCMAP_BYTES = 268_435_456L // 256 MB safety cap per province

        private val ID_REGEX = Regex("^[a-z][a-z0-9-]{0,39}$")
        private val RELEASE_REGEX = Regex("^maps-[0-9]{4}-[0-9]{2}-[0-9]{2}$")
        private val SHA256_REGEX = Regex("^[0-9a-f]{64}$")
        private val ALLOWED_HOSTS = setOf(
            "github.com",
            "release-assets.githubusercontent.com",
            "objects.githubusercontent.com",
            "github-releases.githubusercontent.com"
        )

        fun formatFileSize(bytes: Long): String = when {
            bytes >= 1024L * 1024L -> String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
            bytes >= 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
            else -> "$bytes B"
        }

        fun provinceDownloadUrl(release: String, provinceId: String): String {
            require(RELEASE_REGEX.matches(release)) { "离线地图版本号格式无效：$release" }
            require(ID_REGEX.matches(provinceId)) { "省份标识格式无效：$provinceId" }
            return "$DOWNLOAD_BASE/$release/$provinceId.pcmap"
        }

        fun signalsDownloadUrl(release: String): String {
            require(RELEASE_REGEX.matches(release)) { "路口库版本号格式无效：$release" }
            return "$DOWNLOAD_BASE/$release/china-signals.als1.gz"
        }

        fun parseSignalsMetaJson(rawJson: String): SignalsReleaseMeta {
            val obj = JSONObject(rawJson)
            if (obj.optInt("schema", -1) != 1 || obj.optString("format", "") != "ALS1v2") {
                throw IllegalArgumentException("红绿灯路口库清单格式不兼容")
            }
            val release = obj.optString("release", "")
            val date = obj.optString("date", "")
            val gzSha = obj.optString("gzSha256", "").trim().lowercase(Locale.US)
            val rawSha = obj.optString("rawSha256", "").trim().lowercase(Locale.US)
            val gzBytes = obj.optLong("gzBytes", -1L)
            val rawBytes = obj.optLong("rawBytes", -1L)
            if (!RELEASE_REGEX.matches(release) || release != "maps-$date" ||
                !SHA256_REGEX.matches(gzSha) || !SHA256_REGEX.matches(rawSha) ||
                gzBytes !in 1L..67_108_864L || rawBytes !in 1L..134_217_728L
            ) {
                throw IllegalArgumentException("红绿灯路口库清单参数无效")
            }
            return SignalsReleaseMeta(
                release = release,
                date = date,
                signalCount = obj.optInt("signalCount", 0),
                recordCount = obj.optInt("recordCount", 0),
                rawBytes = rawBytes,
                rawSha256 = rawSha,
                gzBytes = gzBytes,
                gzSha256 = gzSha
            )
        }

        fun parseCatalogJson(rawJson: String): ProvincialMapCatalog {
            val obj = JSONObject(rawJson)
            if (obj.optInt("schema", -1) != 1 ||
                obj.optString("format", "") != "PCMAP001" ||
                obj.optInt("zoom", -1) != PcmapArchiveReader.ZOOM
            ) {
                throw IllegalArgumentException("省级地图清单格式不兼容")
            }
            val release = obj.optString("release", "")
            val date = obj.optString("date", "")
            if (!RELEASE_REGEX.matches(release) || release != "maps-$date") {
                throw IllegalArgumentException("省级地图发布版本无效")
            }
            val arr = obj.optJSONArray("provinces") ?: throw IllegalArgumentException("省份列表缺失")
            if (arr.length() !in 1..64) throw IllegalArgumentException("省份列表数量无效")

            val items = ArrayList<ProvinceMapItem>(arr.length())
            val seenIds = HashSet<String>()
            val seenNames = HashSet<String>()
            for (i in 0 until arr.length()) {
                val p = arr.getJSONObject(i)
                val id = p.optString("id", "").trim()
                val name = p.optString("name", "").trim()
                val bytes = p.optLong("bytes", -1L)
                val sha = p.optString("sha256", "").trim().lowercase(Locale.US)
                if (!ID_REGEX.matches(id) || name.isEmpty() || name.length > 48 ||
                    bytes !in 1L..MAX_PCMAP_BYTES || !SHA256_REGEX.matches(sha)
                ) {
                    throw IllegalArgumentException("省份条目无效：$name")
                }
                if (!seenIds.add(id) || !seenNames.add(name)) {
                    throw IllegalArgumentException("省份列表存在重复条目：$name")
                }
                items += ProvinceMapItem(id = id, name = name, bytes = bytes, sha256 = sha)
            }
            return ProvincialMapCatalog(release = release, date = date, provinces = items)
        }
    }

    private val lock = Any()
    private val metaFile = File(mapsDir, "installed.json")
    @Volatile private var installedCache: List<DownloadedProvinceMap> = emptyList()

    init {
        mapsDir.mkdirs()
        reload()
    }

    fun reload(): List<DownloadedProvinceMap> = synchronized(lock) {
        mapsDir.mkdirs()
        val metaByFile = HashMap<String, DownloadedProvinceMap>()
        if (metaFile.isFile) {
            try {
                val arr = JSONArray(metaFile.readText(StandardCharsets.UTF_8))
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val fn = o.optString("fileName", "")
                    if (fn.isNotEmpty()) {
                        metaByFile[fn] = DownloadedProvinceMap(
                            id = o.optString("id", fn.removeSuffix(".pcmap")),
                            name = o.optString("name", fn.removeSuffix(".pcmap")),
                            release = o.optString("release", ""),
                            bytes = o.optLong("bytes", 0L),
                            sha256 = o.optString("sha256", ""),
                            fileName = fn,
                            tileCount = o.optInt("tileCount", 0)
                        )
                    }
                }
            } catch (_: Exception) {}
        }

        val found = ArrayList<DownloadedProvinceMap>()
        val files = mapsDir.listFiles { f -> f.isFile && f.name.endsWith(".pcmap") }
            ?.sortedBy { it.name } ?: emptyList()
        for (f in files) {
            val existing = metaByFile[f.name]
            val tiles = existing?.tileCount?.takeIf { it > 0 } ?: try {
                PcmapArchiveReader.validateHeader(f)
            } catch (_: Exception) {
                continue
            }
            found += DownloadedProvinceMap(
                id = existing?.id ?: f.name.removeSuffix(".pcmap"),
                name = existing?.name ?: f.name.removeSuffix(".pcmap"),
                release = existing?.release ?: "本地导入",
                bytes = f.length(),
                sha256 = existing?.sha256 ?: "",
                fileName = f.name,
                tileCount = tiles
            )
        }
        installedCache = found
        saveMetaLocked(found)
        found
    }

    fun listInstalled(): List<DownloadedProvinceMap> = installedCache

    fun lookupTileBytes(xyzX: Int, xyzY: Int): ByteArray? {
        val list = installedCache
        if (list.isEmpty()) return null
        for (item in list) {
            val f = File(mapsDir, item.fileName)
            val bytes = PcmapArchiveReader.readTile(f, xyzX, xyzY)
            if (bytes != null) return bytes
        }
        return null
    }

    fun fetchCatalog(isCancelled: () -> Boolean): ProvincialMapCatalog {
        val raw = executeHttps(URL(CATALOG_URL), isCancelled) { conn ->
            val cl = conn.contentLengthLong
            if (cl > MAX_CATALOG_BYTES) throw IOException("省级地图清单过大")
            val out = ByteArrayOutputStream(8192)
            conn.inputStream.use { input ->
                val buf = ByteArray(4096)
                while (true) {
                    if (isCancelled()) throw InterruptedIOException("已取消获取省份列表")
                    val n = input.read(buf)
                    if (n < 0) break
                    if (out.size() + n > MAX_CATALOG_BYTES) throw IOException("省级地图清单过大")
                    out.write(buf, 0, n)
                }
            }
            out.toString(StandardCharsets.UTF_8.name())
        }
        return parseCatalogJson(raw)
    }

    fun downloadProvince(
        catalog: ProvincialMapCatalog,
        province: ProvinceMapItem,
        isCancelled: () -> Boolean,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit
    ): DownloadedProvinceMap {
        mapsDir.mkdirs()
        val url = URL(provinceDownloadUrl(catalog.release, province.id))
        val target = File(mapsDir, "${province.id}.pcmap")
        val tmp = File(mapsDir, "${province.id}.pcmap.tmp")
        if (tmp.exists()) tmp.delete()

        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var written = 0L
            executeHttps(url, isCancelled) { conn ->
                val total = if (conn.contentLengthLong > 0L) conn.contentLengthLong else province.bytes
                if (total > MAX_PCMAP_BYTES) throw IOException("离线地图体积超出限制")
                conn.inputStream.use { input ->
                    FileOutputStream(tmp).use { output ->
                        val buf = ByteArray(16 * 1024)
                        var lastReport = 0L
                        onProgress(0L, total)
                        while (true) {
                            if (isCancelled()) throw InterruptedIOException("地图下载已取消")
                            val n = input.read(buf)
                            if (n < 0) break
                            written += n
                            if (written > MAX_PCMAP_BYTES) throw IOException("离线地图体积超出限制")
                            output.write(buf, 0, n)
                            digest.update(buf, 0, n)
                            if (written - lastReport >= 65_536L || written >= total) {
                                lastReport = written
                                onProgress(written, total)
                            }
                        }
                        output.flush()
                    }
                }
            }

            if (written != province.bytes) {
                throw IOException("文件大小不匹配（预期 ${province.bytes} B，实际 $written B）")
            }
            val gotSha = digest.digest().joinToString("") { "%02x".format(it) }
            if (!gotSha.equals(province.sha256, ignoreCase = true)) {
                throw IOException("SHA-256 校验失败，请重试下载")
            }
            val tileCount = PcmapArchiveReader.validateHeader(tmp)

            synchronized(lock) {
                if (target.exists()) target.delete()
                if (!tmp.renameTo(target)) {
                    FileInputStream(tmp).use { inp ->
                        FileOutputStream(target).use { out -> inp.copyTo(out) }
                    }
                    tmp.delete()
                }
                val entry = DownloadedProvinceMap(
                    id = province.id,
                    name = province.name,
                    release = catalog.release,
                    bytes = written,
                    sha256 = gotSha,
                    fileName = target.name,
                    tileCount = tileCount
                )
                val updated = installedCache.filterNot { it.id == province.id } + entry
                installedCache = updated.sortedBy { it.name }
                saveMetaLocked(installedCache)
                return entry
            }
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }

    fun importLocalPcmap(input: InputStream, displayName: String): DownloadedProvinceMap {
        mapsDir.mkdirs()
        val safeBase = displayName.substringBeforeLast('.').trim()
            .replace(Regex("[^a-zA-Z0-9\\u4e00-\\u9fa5_-]"), "")
            .ifEmpty { "custom-${System.currentTimeMillis() % 100000}" }
        val fileId = "local-${safeBase.hashCode().toUInt().toString(16)}"
        val target = File(mapsDir, "$fileId.pcmap")
        val tmp = File(mapsDir, "$fileId.pcmap.tmp")
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var written = 0L
            FileOutputStream(tmp).use { out ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    written += n
                    if (written > MAX_PCMAP_BYTES) throw IOException("离线地图超过 256MB 限制")
                    out.write(buf, 0, n)
                    digest.update(buf, 0, n)
                }
                out.flush()
            }
            val tileCount = PcmapArchiveReader.validateHeader(tmp)
            val sha = digest.digest().joinToString("") { "%02x".format(it) }
            synchronized(lock) {
                if (target.exists()) target.delete()
                tmp.renameTo(target)
                val entry = DownloadedProvinceMap(
                    id = fileId,
                    name = safeBase,
                    release = "本地导入",
                    bytes = written,
                    sha256 = sha,
                    fileName = target.name,
                    tileCount = tileCount
                )
                installedCache = (installedCache.filterNot { it.id == fileId } + entry).sortedBy { it.name }
                saveMetaLocked(installedCache)
                return entry
            }
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }

    fun fetchSignalsMeta(isCancelled: () -> Boolean): SignalsReleaseMeta {
        val raw = executeHttps(URL(SIGNALS_META_URL), isCancelled) { conn ->
            val out = ByteArrayOutputStream(2048)
            conn.inputStream.use { inp ->
                val buf = ByteArray(2048)
                while (true) {
                    if (isCancelled()) throw InterruptedIOException("已取消")
                    val n = inp.read(buf)
                    if (n < 0) break
                    if (out.size() + n > MAX_CATALOG_BYTES) throw IOException("路口库清单过大")
                    out.write(buf, 0, n)
                }
            }
            out.toString(StandardCharsets.UTF_8.name())
        }
        return parseSignalsMetaJson(raw)
    }

    fun downloadNationwideSignals(
        targetAlsFile: File,
        isCancelled: () -> Boolean,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit
    ): SignalsReleaseMeta {
        val meta = fetchSignalsMeta(isCancelled)
        targetAlsFile.parentFile?.mkdirs()
        val gzTmp = File(targetAlsFile.parentFile, "china-signals.als1.gz.tmp")
        val rawTmp = File(targetAlsFile.parentFile, "china-signals.als1.tmp")
        gzTmp.delete(); rawTmp.delete()
        try {
            val gzDigest = MessageDigest.getInstance("SHA-256")
            var writtenGz = 0L
            executeHttps(URL(signalsDownloadUrl(meta.release)), isCancelled) { conn ->
                val total = if (conn.contentLengthLong > 0L) conn.contentLengthLong else meta.gzBytes
                conn.inputStream.use { inp ->
                    FileOutputStream(gzTmp).use { out ->
                        val buf = ByteArray(16 * 1024)
                        var lastReport = 0L
                        onProgress(0L, total)
                        while (true) {
                            if (isCancelled()) throw InterruptedIOException("下载已取消")
                            val n = inp.read(buf)
                            if (n < 0) break
                            writtenGz += n
                            out.write(buf, 0, n)
                            gzDigest.update(buf, 0, n)
                            if (writtenGz - lastReport >= 65_536L || writtenGz >= total) {
                                lastReport = writtenGz
                                onProgress(writtenGz, total)
                            }
                        }
                        out.flush()
                    }
                }
            }
            val gotGzSha = gzDigest.digest().joinToString("") { "%02x".format(it) }
            if (writtenGz != meta.gzBytes || !gotGzSha.equals(meta.gzSha256, ignoreCase = true)) {
                throw IOException("红绿灯路口库 SHA-256 校验失败")
            }
            val rawDigest = MessageDigest.getInstance("SHA-256")
            var writtenRaw = 0L
            GZIPInputStream(FileInputStream(gzTmp)).use { gzin ->
                FileOutputStream(rawTmp).use { out ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = gzin.read(buf)
                        if (n < 0) break
                        writtenRaw += n
                        out.write(buf, 0, n)
                        rawDigest.update(buf, 0, n)
                    }
                    out.flush()
                }
            }
            gzTmp.delete()
            val gotRawSha = rawDigest.digest().joinToString("") { "%02x".format(it) }
            if (writtenRaw != meta.rawBytes || !gotRawSha.equals(meta.rawSha256, ignoreCase = true)) {
                throw IOException("解压后的路口库校验失败")
            }
            val verify = SignalApproachStore.open(rawTmp)
                ?: throw IOException("解压后的路口库格式无效")
            verify.close()
            if (targetAlsFile.exists()) targetAlsFile.delete()
            if (!rawTmp.renameTo(targetAlsFile)) {
                FileInputStream(rawTmp).use { inp ->
                    FileOutputStream(targetAlsFile).use { out -> inp.copyTo(out) }
                }
                rawTmp.delete()
            }
            return meta
        } catch (e: Exception) {
            gzTmp.delete()
            rawTmp.delete()
            throw e
        }
    }

    fun deleteProvince(id: String): Boolean = synchronized(lock) {
        val item = installedCache.firstOrNull { it.id == id } ?: return false
        File(mapsDir, item.fileName).delete()
        installedCache = installedCache.filterNot { it.id == id }
        saveMetaLocked(installedCache)
        true
    }

    private fun saveMetaLocked(items: List<DownloadedProvinceMap>) {
        try {
            val arr = JSONArray()
            for (it in items) {
                arr.put(
                    JSONObject()
                        .put("id", it.id)
                        .put("name", it.name)
                        .put("release", it.release)
                        .put("bytes", it.bytes)
                        .put("sha256", it.sha256)
                        .put("fileName", it.fileName)
                        .put("tileCount", it.tileCount)
                )
            }
            val tmp = File(mapsDir, "installed.json.tmp")
            tmp.writeText(arr.toString(2), StandardCharsets.UTF_8)
            if (metaFile.exists()) metaFile.delete()
            tmp.renameTo(metaFile)
        } catch (_: Exception) {}
    }

    private fun <T> executeHttps(
        initialUrl: URL,
        isCancelled: () -> Boolean,
        handler: (HttpsURLConnection) -> T
    ): T {
        var curUrl = initialUrl
        repeat(6) {
            if (isCancelled()) throw InterruptedIOException("已取消")
            if (!curUrl.protocol.equals("https", ignoreCase = true) ||
                curUrl.host.lowercase(Locale.US) !in ALLOWED_HOSTS
            ) {
                throw IllegalArgumentException("不受信任的下载地址：${curUrl.host}")
            }
            val conn = (curUrl.openConnection() as HttpsURLConnection)
            try {
                conn.instanceFollowRedirects = false
                conn.connectTimeout = 15_000
                conn.readTimeout = 25_000
                conn.useCaches = false
                conn.setRequestProperty("Accept-Encoding", "identity")
                conn.setRequestProperty("User-Agent", USER_AGENT)
                val code = conn.responseCode
                when (code) {
                    200 -> return handler(conn)
                    301, 302, 303, 307, 308 -> {
                        val loc = conn.getHeaderField("Location")
                            ?: throw IOException("GitHub 下载跳转缺少地址")
                        curUrl = URL(curUrl, loc)
                    }
                    404 -> throw IOException("github.com 暂未找到该离线地图包（HTTP 404）")
                    else -> throw IOException("GitHub 连接失败（HTTP $code）")
                }
            } finally {
                conn.disconnect()
            }
        }
        throw IOException("GitHub 下载跳转次数过多")
    }
}
