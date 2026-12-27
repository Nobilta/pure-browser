package com.purebrowser.update

import com.purebrowser.core.readCancellable
import androidx.core.content.edit
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.purebrowser.core.Hex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import okhttp3.Call
import okhttp3.Request
import okhttp3.Response
import java.net.URI
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

/** User-initiated updates from the public repository, isolated from webpage downloads. */
class UpdateRepository internal constructor(
    context: Context,
    private val newCall: (Request) -> Call = { com.purebrowser.network.BrowserNetwork.newCall(it, 5, 10) },
    private val mirror: Source? = cnb,
    private val now: () -> Long = System::currentTimeMillis,
    private val usableSpace: (File) -> Long = { dir ->
        val manager = context.applicationContext.getSystemService(android.os.storage.StorageManager::class.java)
        val allocatable = runCatching {
            manager?.getAllocatableBytes(manager.getUuidForPath(dir))
        }.getOrNull()
        if (allocatable != null && allocatable > 0L) allocatable else dir.usableSpace
    },
) {
    private val app = context.applicationContext
    data class Source(val releases: String, val latest: String, val retryKey: String, val manifest: Boolean = false) {
        fun asset(tag: String, name: String) = "$releases/download/$tag/$name"
    }
    data class Release(val versionName: String, val notes: String, val name: String,
        val size: Long?, val sha256: String, val source: Source, val versionCode: Long? = null)
    enum class Problem { NETWORK, NO_RELEASE, RATE_LIMIT, INVALID, INCOMPATIBLE, FILE, VERIFICATION }
    class Failure(val problem: Problem) : IOException(problem.name)

    private val installed get() = app.packageManager.getPackageInfo(app.packageName, 0)
    val currentVersion: String get() = installed.versionName.orEmpty()
    val currentCode: Long get() = installed.longVersionCode
    val supported: Boolean get() = app.packageName == PACKAGE
    private val preferences = app.getSharedPreferences("app_updates", Context.MODE_PRIVATE)
    private val directory get() = File(app.cacheDir, "updates").apply { mkdirs() }

    suspend fun check(): Release? = withContext(Dispatchers.IO) { checkLock.withLock {
        if (!supported) throw Failure(Problem.INCOMPATIBLE)
        // An up-to-date mirror may lag behind GitHub. Only a newer, valid release ends the search.
        for (source in listOfNotNull(mirror, github).distinct()) {
            try {
                val release = withTimeout(if (source == github) GITHUB_TIMEOUT_MS else MIRROR_TIMEOUT_MS) { checkSource(source) }
                if (release != null) checkCompatibility(release)
                if (release != null || source == github) return@withLock release
            } catch (error: TimeoutCancellationException) {
                coroutineContext.ensureActive()
                if (source == github) throw Failure(Problem.NETWORK)
            } catch (error: kotlinx.coroutines.CancellationException) { throw error }
            catch (error: Failure) { if (source == github) throw error }
            catch (_: org.json.JSONException) { if (source == github) throw Failure(Problem.INVALID) }
        }
        null
    } }

    private suspend fun checkSource(source: Source): Release? {
        val release = JSONObject(text(source, source.latest))
        if (source.manifest) {
            val version = release.getString("versionName")
            val name = "PureBrowser-v$version-release.apk"
            val code = release.getLong("versionCode")
            val size = release.getLong("size")
            val hash = release.getString("sha256")
            if (release.getInt("schemaVersion") != 1 || release.getString("packageName") != PACKAGE ||
                release.getString("name") != name || code !in 1..2_100_000_000L || size !in 1..MAX_BYTES ||
                !hash.matches(Regex("[0-9a-f]{64}"))) throw Failure(Problem.INVALID)
            val newer = compareVersions(version, currentVersion) > 0
            if (release.getInt("minSdk") !in 1..Build.VERSION.SDK_INT ||
                release.getString("abi") !in Build.SUPPORTED_ABIS) throw Failure(Problem.INCOMPATIBLE)
            if (!newer) return null
            if (code <= currentCode) throw Failure(Problem.INVALID)
            return Release(version, release.getString("notes").take(12_000), name, size, hash, source, code)
        }
        if (release.optBoolean("prerelease") || release.optBoolean("draft")) throw Failure(Problem.NO_RELEASE)
        val tag = release.getString("tag_name")
        if (!tag.startsWith("v")) throw Failure(Problem.INVALID)
        val version = tag.drop(1)
        if (compareVersions(version, currentVersion) <= 0) return null
        val name = "PureBrowser-$tag-release.apk"
        val assets = release.getJSONArray("assets")
        val matching = (0 until assets.length()).map { assets.getJSONObject(it) }.filter { it.optString("name") == name }
        if (matching.isEmpty()) throw Failure(Problem.NO_RELEASE)
        val apk = matching.singleOrNull() ?: throw Failure(Problem.INVALID)
        val size = if (apk.has("size")) apk.getLong("size") else null
        if (size != null && size !in 1..MAX_BYTES) throw Failure(Problem.INVALID)
        val hash = checksum(text(source, source.asset(tag, "SHA256SUMS")), name)
        if (!apk.isNull("digest") && apk.getString("digest") != "sha256:$hash") throw Failure(Problem.INVALID)
        return Release(version, release.optString("body").take(12_000), name, size, hash, source)
    }

    suspend fun download(release: Release, progress: suspend (Long) -> Unit): File = withContext(Dispatchers.IO) { downloadLock.withLock {
        val folder = directory
        val apk = File(folder, "${release.sha256}.apk")
        var part: File? = null
        try {
            if (!supported || compareVersions(release.versionName, currentVersion) <= 0) throw Failure(Problem.INCOMPATIBLE)
            checkCompatibility(release)
            if (!folder.isDirectory) throw Failure(Problem.FILE)
            // Keep a verified package immutable while the system installer may be reading it.
            // The lock also prevents a cancelled dialog's cleanup from touching a new transfer.
            folder.listFiles()?.filter { it.extension == "part" || now() - it.lastModified() > 24 * 60 * 60_000L }
                ?.filter { it != apk }?.forEach { it.delete() }
            if (apk.exists()) {
                val verified = try {
                    verify(apk, release)
                    true
                }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (e: Exception) {
                    // The cache file is named by its sha256, so a package without a lib/<abi> for
                    // this device stays incompatible however often the same bytes are fetched.
                    if (e is Failure && e.problem == Problem.INCOMPATIBLE) throw e
                    if (!apk.delete()) throw Failure(Problem.FILE)
                    false
                }
                if (verified) {
                    progress(apk.length())
                    return@withLock apk
                }
            }
            if (release.size != null && usableSpace(folder) < release.size * 2) throw Failure(Problem.FILE)
            val temporary = File.createTempFile("download-", ".part", folder).also { part = it }
            withFallback(release.source) { source ->
                progress(0)
                // Opening the same temporary file truncates an interrupted source's bytes.
                temporary.outputStream().use { output ->
                    request(source, source.asset("v${release.versionName}", release.name)) { connection ->
                        val reported = connection.body.contentLength()
                        if (reported > MAX_BYTES || (release.size != null && reported >= 0 && reported != release.size)) throw Failure(Problem.VERIFICATION)
                        val expected = release.size ?: reported.takeIf { it >= 0 }
                        val digest = MessageDigest.getInstance("SHA-256")
                        var written = 0L
                        connection.body.byteStream().use { input ->
                            val buffer = ByteArray(64 * 1024)
                            var lastProgress = 0L
                            while (true) {
                                coroutineContext.ensureActive()
                                val read = input.read(buffer)
                                if (read < 0) break
                                written += read
                                if (written > MAX_BYTES || (expected != null && written > expected)) throw Failure(Problem.VERIFICATION)
                                try { output.write(buffer, 0, read) }
                                catch (_: IOException) { throw Failure(Problem.FILE) }
                                digest.update(buffer, 0, read)
                                if (written - lastProgress >= 128 * 1024 || written == expected) {
                                    progress(written); lastProgress = written
                                }
                            }
                        }
                        if (expected != null && written < expected) throw Failure(Problem.NETWORK)
                        if (Hex.encode(digest.digest()) != release.sha256) throw Failure(Problem.VERIFICATION)
                    }
                    output.fd.sync()
                }
            }
            coroutineContext.ensureActive()
            verifyPackage(temporary, release)
            if (!temporary.renameTo(apk)) throw Failure(Problem.FILE)
            apk
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Failure) { throw e }
        catch (e: IOException) { throw Failure(Problem.FILE) }
        catch (e: Exception) { throw Failure(Problem.NETWORK) }
        finally { part?.delete() }
    } }

    /** Recheck the exact internal file before sharing it with the system installer. */
    suspend fun verify(file: File, release: Release) = withContext(Dispatchers.IO) {
        try {
            if (file.canonicalFile != File(directory, "${release.sha256}.apk").canonicalFile || (release.size != null && file.length() != release.size))
                throw Failure(Problem.VERIFICATION)
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val bytes = ByteArray(64 * 1024)
                while (true) {
                    coroutineContext.ensureActive()
                    val count = input.read(bytes)
                    if (count < 0) break
                    digest.update(bytes, 0, count)
                }
            }
            if (Hex.encode(digest.digest()) != release.sha256) throw Failure(Problem.VERIFICATION)
            verifyPackage(file, release)
        } catch (e: Failure) { throw e }
        catch (_: IOException) { throw Failure(Problem.FILE) }
    }

    private fun incompatibilityKey(release: Release) =
        "${release.versionName}:${release.sha256}:${Build.SUPPORTED_ABIS.sorted().joinToString(",")}"

    private fun checkCompatibility(release: Release) {
        if (preferences.getString(LAST_INCOMPATIBLE, null) == incompatibilityKey(release)) {
            throw Failure(Problem.INCOMPATIBLE)
        }
    }

    private fun verifyPackage(file: File, release: Release) {
        val pm = app.packageManager
        val archive = pm.getPackageArchiveInfo(file.path, PackageManager.GET_SIGNING_CERTIFICATES)
            ?: throw Failure(Problem.VERIFICATION)
        val current = pm.getPackageInfo(app.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        val signatures = archive.signingInfo?.apkContentsSigners.orEmpty()
        val trusted = current.signingInfo?.apkContentsSigners.orEmpty()
        // Key rotation is deliberately not inferred from untrusted signing history.
        if (archive.packageName != PACKAGE ||
            archive.longVersionCode <= current.longVersionCode || archive.versionName != release.versionName ||
            (release.versionCode != null && archive.longVersionCode != release.versionCode) ||
            (archive.applicationInfo?.minSdkVersion ?: Int.MAX_VALUE) > Build.VERSION.SDK_INT ||
            signatures.size != 1 || trusted.size != 1 || signatures[0] != trusted[0]) throw Failure(Problem.VERIFICATION)
        val abis = java.util.zip.ZipFile(file).use { zip ->
            zip.entries().asSequence().map { it.name }.filter { it.startsWith("lib/") && it.endsWith(".so") }
                .map { it.split('/')[1] }.toSet()
        }
        if (abis.none { it in Build.SUPPORTED_ABIS }) {
            // Only a known ABI mismatch is reusable. A missing ABI list is inconclusive.
            if (abis.isNotEmpty() && Build.SUPPORTED_ABIS.isNotEmpty()) {
                preferences.edit(commit = true) { putString(LAST_INCOMPATIBLE, incompatibilityKey(release)) }
            }
            file.delete()
            throw Failure(Problem.INCOMPATIBLE)
        }
    }

    private suspend fun <T> withFallback(preferred: Source, action: suspend (Source) -> T): T {
        try { return action(preferred) }
        catch (e: Failure) {
            if (mirror == null || e.problem !in setOf(Problem.NETWORK, Problem.NO_RELEASE, Problem.RATE_LIMIT)) throw e
        }
        return action(if (preferred == github) requireNotNull(mirror) else github)
    }

    private suspend fun text(source: Source, url: String): String = request(source, url) { connection ->
        val limit = 128 * 1024
        if (connection.body.contentLength() > limit) throw Failure(Problem.INVALID)
        connection.body.byteStream().use { input ->
            val bytes = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                coroutineContext.ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                if (bytes.size() + count > limit) throw Failure(Problem.INVALID)
                bytes.write(buffer, 0, count)
            }
            bytes.toString(Charsets.UTF_8.name())
        }
    }

    private suspend fun <T> request(source: Source, url: String, read: suspend (Response) -> T): T {
        if (preferences.getLong(source.retryKey, 0) > now()) throw Failure(Problem.RATE_LIMIT)
        try {
            var current = url
            repeat(6) { hop ->
                coroutineContext.ensureActive()
                if (!safeUrl(current)) throw Failure(Problem.INVALID)
                val request = Request.Builder().url(current)
                    .header("User-Agent", "PureBrowser-Updater").header("Accept-Encoding", "identity")
                    .build()
                var result: T? = null
                var complete = false
                newCall(request).readCancellable { connection ->
                    when (connection.code) {
                        200 -> { result = read(connection); complete = true }
                        301, 302, 303, 307, 308 -> {
                            if (hop == 5) throw Failure(Problem.NETWORK)
                            val location = connection.header("Location") ?: throw Failure(Problem.NETWORK)
                            current = try {
                                URI(current).resolve(location).toString()
                            } catch (_: IllegalArgumentException) {
                                throw Failure(Problem.NETWORK)
                            }
                        }
                        404 -> throw Failure(Problem.NO_RELEASE)
                        403, 429 -> {
                            val seconds = connection.header("Retry-After")?.toLongOrNull()
                            val reset = connection.header("X-RateLimit-Reset")?.toLongOrNull()
                            val delay = (seconds?.coerceIn(60, 86_400)?.times(1000)
                                ?: reset?.let { it.coerceAtMost(Long.MAX_VALUE / 1000) * 1000 - now() }
                                ?: 15 * 60_000L).coerceIn(60_000L, 24 * 60 * 60_000L)
                            preferences.edit { putLong(source.retryKey, now() + delay) }
                            throw Failure(Problem.RATE_LIMIT)
                        }
                        else -> throw Failure(Problem.NETWORK)
                    }
                }
                if (complete) {
                    @Suppress("UNCHECKED_CAST")
                    return result as T
                }
            }
            throw Failure(Problem.NETWORK)
        } catch (e: Failure) { throw e }
        catch (_: IOException) { coroutineContext.ensureActive(); throw Failure(Problem.NETWORK) }
    }

    companion object {
        const val PACKAGE = "com.purebrowser"
        const val REPOSITORY = "https://github.com/Nobilta/pure-browser"
        val github = Source("$REPOSITORY/releases", "https://api.github.com/repos/Nobilta/pure-browser/releases/latest", "retry_after_GITHUB")
        const val CNB_REPOSITORY = "https://cnb.cool/pure-browser/pure-browser-release"
        val cnb = Source("$CNB_REPOSITORY/-/releases",
            "$CNB_REPOSITORY/-/releases/download/update-channel/latest.json", "retry_after_CNB", manifest = true)
        private const val MIRROR_TIMEOUT_MS = 6_000L
        private const val GITHUB_TIMEOUT_MS = 20_000L
        private const val MAX_BYTES = 128L * 1024 * 1024
        private const val LAST_INCOMPATIBLE = "last_incompatible_abi"
        private val checkLock = Mutex()
        private val downloadLock = Mutex()
        private val hosts = setOf("api.github.com", "cnb.cool", "asset.cnb.cool", "github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com")
        internal fun safeUrl(value: String): Boolean = runCatching {
            val uri = URI(value)
            uri.scheme == "https" && uri.host in hosts && uri.rawUserInfo == null &&
                uri.port in listOf(-1, 443) && uri.rawFragment == null && value.length <= 16_384
        }.getOrDefault(false)

        internal fun compareVersions(left: String, right: String): Int {
            fun parts(version: String): List<Int> {
                val numbers = version.split('.')
                if (numbers.size !in 2..3 || numbers.any { !it.matches(Regex("0|[1-9][0-9]{0,8}")) })
                    throw Failure(Problem.INVALID)
                return numbers.map(String::toInt)
            }
            val a = parts(left)
            val b = parts(right)
            for (index in 0..2) {
                val order = a.getOrElse(index) { 0 }.compareTo(b.getOrElse(index) { 0 })
                if (order != 0) return order
            }
            return 0
        }

        internal fun checksum(sums: String, name: String): String {
            val line = sums.lineSequence().singleOrNull { it.substringAfter("  ", "") == name }
                ?: throw Failure(Problem.INVALID)
            return line.substringBefore("  ").takeIf { it.matches(Regex("[0-9a-f]{64}")) }
                ?: throw Failure(Problem.INVALID)
        }
    }
}
