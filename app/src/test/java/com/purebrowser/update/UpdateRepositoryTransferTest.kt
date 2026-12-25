package com.purebrowser.update

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import com.purebrowser.core.Hex
import com.purebrowser.update.UpdateRepository.Problem
import com.purebrowser.update.UpdateRepository.Source
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBuild
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Protocol
import okhttp3.ResponseBody
import okhttp3.MediaType
import okio.buffer
import okio.source
import java.net.SocketTimeoutException
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class UpdateRepositoryTransferTest {
    private val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
        override fun getApplicationContext(): Context = this
        override fun getPackageName() = UpdateRepository.PACKAGE
    }
    private val preferences get() = context.getSharedPreferences("app_updates", Context.MODE_PRIVATE)
    private val folder get() = File(context.cacheDir, "updates")
    private val requests = mutableListOf<String>()
    private val responses = mutableMapOf<String, () -> okhttp3.Response>()
    private var clock = 1_000_000L
    private lateinit var archive: PackageInfo
    private lateinit var apk: ByteArray
    private val mirror = Source("https://cnb.cool/example/browser/-/releases",
        "https://cnb.cool/example/browser/-/releases/download/update-channel/latest.json", "retry_after_CNB")
    private val github = UpdateRepository.github
    private val mirrorSums = mirror.asset("v2.0", "SHA256SUMS")
    private val githubSums = github.asset("v2.0", "SHA256SUMS")
    private val assetName = "PureBrowser-v2.0-release.apk"

    @Before fun reset() {
        preferences.edit().clear().commit()
        folder.deleteRecursively()
        requests.clear()
        responses.clear()
        clock = 1_000_000L
        ShadowBuild.setSupportedAbis(arrayOf("arm64-v8a"))
        shadowOf(context.packageManager).installPackage(packageInfo(1, "1.0"))
        archive = packageInfo(2, "2.0")
        apk = ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).use { zip ->
                zip.setLevel(0)
                zip.putNextEntry(ZipEntry("lib/arm64-v8a/libfixture.so").apply { time = 0 })
                zip.write(ByteArray(200_000) { (it % 251).toByte() })
                zip.closeEntry()
            }
        }.toByteArray()
        for (source in listOf(mirror, github)) {
            responses[source.latest] = { Response(latest().toByteArray()) }
            responses[source.asset("v2.0", "SHA256SUMS")] = { Response(sums().toByteArray()) }
            responses[source.asset("v2.0", assetName)] = { Response(apk) }
        }
    }

    private fun packageInfo(code: Long, version: String, certificate: String = "1234") = PackageInfo().apply {
        packageName = UpdateRepository.PACKAGE
        longVersionCode = code
        versionName = version
        applicationInfo = ApplicationInfo().apply {
            packageName = UpdateRepository.PACKAGE
            minSdkVersion = 29
        }
        signingInfo = SigningInfo().also { shadowOf(it).setSignatures(arrayOf(Signature(certificate))) }
    }

    private fun latest(tag: String = "v2.0", prerelease: Boolean = false) = JSONObject()
        .put("tag_name", tag).put("prerelease", prerelease).put("body", "Changes")
        .put("assets", JSONArray().put(JSONObject().put("name", assetName).put("size", apk.size))).toString()

    private fun sums() = Hex.encode(MessageDigest.getInstance("SHA-256").digest(apk)) + "  " + assetName

    private fun repository(mirror: Source? = this.mirror, usableSpace: (File) -> Long = { it.usableSpace }) =
        UpdateRepository(context, mirror = mirror, newCall = { request ->
            assertNull(request.header("Authorization"))
            val url = request.url.toString()
            requests += url
            folder.listFiles()?.filter { it.extension == "part" }?.forEach {
                shadowOf(context.packageManager).setPackageArchiveInfo(it.path, archive)
            }
            TestCall(request, responses.getValue(url))
        }, now = { clock }, usableSpace = usableSpace)

    private class TestCall(private val request: Request, private val response: () -> okhttp3.Response,
        private val onCancel: () -> Unit = {}) : Call {
        private var cancelled = false
        override fun <T : Any> tag(type: kotlin.reflect.KClass<T>): T? = null
        override fun <T> tag(type: Class<out T>): T? = null
        override fun <T : Any> tag(type: kotlin.reflect.KClass<T>, computeIfAbsent: () -> T): T = computeIfAbsent()
        override fun <T : Any> tag(type: Class<T>, computeIfAbsent: () -> T): T = computeIfAbsent()
        override fun request() = request
        override fun execute() = response()
        override fun enqueue(responseCallback: Callback) = error("Synchronous request expected")
        override fun cancel() { cancelled = true; onCancel() }
        override fun isExecuted() = true
        override fun isCanceled() = cancelled
        override fun timeout() = okio.Timeout.NONE
        override fun clone(): Call = TestCall(request, response, onCancel)
    }

    private suspend fun fails(problem: Problem, action: suspend () -> Unit) {
        val error = runCatching { action() }.exceptionOrNull()
        assertTrue("Expected $problem, got $error", error is UpdateRepository.Failure)
        assertEquals(problem, (error as UpdateRepository.Failure).problem)
    }

    @Test fun cancellingBlockedUpdateDisconnectsAndReleasesTheCheckLock() = runBlocking {
        val entered = java.util.concurrent.CountDownLatch(1)
        val closed = java.util.concurrent.CountDownLatch(1)
        val repo = UpdateRepository(context, mirror = null, newCall = { request ->
            TestCall(request, {
                Response(stream = object : InputStream() {
                    override fun read(): Int { entered.countDown(); closed.await(5, java.util.concurrent.TimeUnit.SECONDS); throw IOException("closed") }
                })
            }, { closed.countDown() })
        })
        val job = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch { repo.check() }
        try {
            assertTrue(entered.await(3, java.util.concurrent.TimeUnit.SECONDS))
            job.cancel()
            assertTrue(closed.await(2, java.util.concurrent.TimeUnit.SECONDS))
            kotlinx.coroutines.withTimeout(2_000) { job.join() }
            assertTrue(job.isCancelled)
            kotlinx.coroutines.withTimeout(2_000) {
                // A second request reaches the transport instead of remaining behind the cancelled check.
                fails(Problem.NETWORK) { repo.check() }
            }
        } finally { job.cancel(); closed.countDown() }
    }

    @Test fun everyCheckFetchesMirrorAndItsCdnManifest() = runBlocking {
        val cdn = "https://asset.cnb.cool/attach/pure-update.json"
        responses[mirrorSums] = { Response(status = 302, headers = mapOf("Location" to cdn)) }
        responses[cdn] = { Response(sums().toByteArray()) }
        val release = repository().check()!!
        assertEquals(mirror, release.source)
        assertEquals(release, repository().check())
        assertEquals(List(2) { listOf(mirror.latest, mirrorSums, cdn) }.flatten(), requests)
    }

    @Test fun aNewReleaseIsDetectedImmediatelyAfterAnUpToDateCheck() = runBlocking {
        responses[mirror.latest] = { Response(latest("v1.0").toByteArray()) }
        responses[github.latest] = { Response(latest("v1.0").toByteArray()) }
        assertNull(repository().check())
        responses[mirror.latest] = { Response(latest().toByteArray()) }
        assertEquals("2.0", repository().check()!!.versionName)
        assertEquals(listOf(mirror.latest, github.latest, mirror.latest, mirrorSums), requests)
    }

    @Test fun githubOnlyBuildNeverContactsMirror() = runBlocking {
        assertEquals(github, repository(null).check()!!.source)
        assertEquals(listOf(github.latest, githubSums), requests)
        requests.clear()
        responses[github.latest] = { Response(status = 503) }
        fails(Problem.NETWORK) { repository(null).check() }
        assertEquals(listOf(github.latest), requests)
    }

    @Test fun unavailableMirrorFallsBackOnceAndKeepsGithubAsTheDownloadSource() = runBlocking {
        val unavailable = listOf<() -> okhttp3.Response>(
            { throw SocketTimeoutException("connect timeout") },
            { throw IOException("connection reset") },
            { Response(status = 404) }, { Response(status = 429) }, { Response(status = 503) },
            { Response(latest(prerelease = true).toByteArray()) },
        )
        for (response in unavailable) {
            reset()
            responses[mirror.latest] = response
            val release = repository().check()!!
            assertEquals(github, release.source)
            assertEquals(listOf(mirror.latest, github.latest, githubSums), requests)
        }
    }

    @Test fun missingMirrorManifestAlsoFallsBack() = runBlocking {
        responses[mirrorSums] = { Response(status = 404) }
        assertEquals(github, repository().check()!!.source)
        assertEquals(listOf(mirror.latest, mirrorSums, github.latest, githubSums), requests)
    }

    @Test fun oneSourcesRateLimitDoesNotBlockTheOtherAndExpires() = runBlocking {
        responses[mirror.latest] = {
            Response(status = 429, headers = mapOf("Retry-After" to "900"))
        }
        assertEquals(github, repository().check()!!.source)
        requests.clear()
        clock += 6 * 60_000
        assertEquals(github, repository().check()!!.source)
        assertEquals(listOf(github.latest, githubSums), requests)
        requests.clear()
        clock += 10 * 60_000
        responses[mirror.latest] = { Response(latest().toByteArray()) }
        assertEquals(mirror, repository().check()!!.source)
        assertEquals(listOf(mirror.latest, mirrorSums), requests)
    }

    @Test fun legacyCacheIsIgnoredEvenWhenFresh() = runBlocking {
        preferences.edit().putLong("checked_at", clock).putString("source", "GITHUB").putString("manifest", "old metadata")
            .putLong("retry_after", clock + 900_000).commit()
        assertEquals(mirror, repository().check()!!.source)
        assertEquals(listOf(mirror.latest, mirrorSums), requests)
    }

    @Test fun invalidMetadataAndUnexpectedRedirectsAreRejectedBeforeUsingGithub() = runBlocking {
        val invalid = listOf<() -> okhttp3.Response>(
            { Response("not json".toByteArray()) },
            { Response("wrong file".toByteArray()) },
            { Response("wrong checksum".toByteArray()) },
            { Response(status = 302, headers = mapOf("Location" to "https://evil.example/pure-update.json")) },
            { Response(status = 302, headers = mapOf("Location" to "broken redirect")) },
        )
        for (response in invalid) {
            reset()
            responses[mirrorSums] = response
            assertEquals(github, repository().check()!!.source)
            assertEquals(listOf(mirror.latest, mirrorSums, github.latest, githubSums), requests)
        }
        reset()
        responses[mirror.latest] = { Response(latest("v../../other").toByteArray()) }
        assertEquals(github, repository().check()!!.source)
        assertEquals(listOf(mirror.latest, github.latest, githubSums), requests)
    }

    @Test fun bothUnavailableSourcesStopAfterOneAttemptEach() = runBlocking {
        responses[mirror.latest] = { throw SocketTimeoutException() }
        responses[github.latest] = { Response(status = 503) }
        fails(Problem.NETWORK) { repository().check() }
        assertEquals(listOf(mirror.latest, github.latest), requests)
    }

    @Test fun interruptedDownloadsRestartTheSameVersionOnTheOtherSource() = runBlocking {
        for (preferred in listOf(mirror, github)) {
            reset()
            val release = repository().check()!!.copy(source = preferred)
            val asset = release.source.asset("v${release.versionName}", release.name)
            requests.clear()
            responses[asset] = { Response(apk, stream = ByteArrayInputStream(apk.copyOf(150_000))) }
            val progress = mutableListOf<Long>()
            val file = repository().download(release) { progress += it }
            assertArrayEquals(apk, file.readBytes())
            val other = listOf(mirror, github).single { it != preferred }
            assertEquals(listOf(asset, other.asset("v2.0", assetName)), requests)
            assertEquals(2, progress.count { it == 0L })
            assertTrue(progress[1] > 0)
            assertEquals(apk.size.toLong(), progress.last())
            assertEquals(listOf(file), folder.listFiles()!!.toList())
            shadowOf(context.packageManager).setPackageArchiveInfo(file.path, archive)
            repository().verify(file, release)
        }
    }

    @Test fun malformedDownloadRedirectFallsBackToTheSameVerifiedRelease() = runBlocking {
        val release = repository().check()!!
        val asset = release.source.asset("v${release.versionName}", release.name)
        requests.clear()
        responses[asset] = { Response(status = 302, headers = mapOf("Location" to "broken redirect")) }
        val file = repository().download(release) {}
        assertEquals(listOf(asset, github.asset("v2.0", assetName)), requests)
        assertArrayEquals(apk, file.readBytes())
        assertEquals(listOf(file), folder.listFiles()!!.toList())
    }

    @Test fun downloadRateLimitFallsBackAndAVerifiedFileNeedsNoNetwork() = runBlocking {
        val release = repository().check()!!
        val asset = release.source.asset("v${release.versionName}", release.name)
        requests.clear()
        responses[asset] = { Response(status = 429) }
        val file = repository().download(release) {}
        assertEquals(listOf(asset, github.asset("v2.0", assetName)), requests)
        shadowOf(context.packageManager).setPackageArchiveInfo(file.path, archive)
        requests.clear()
        assertEquals(file, repository().download(release) {})
        assertTrue(requests.isEmpty())
    }

    @Test fun hashAndSignatureFailuresDoNotTryTheOtherSource() = runBlocking {
        for (badSignature in listOf(false, true)) {
            reset()
            val release = repository().check()!!
            val asset = release.source.asset("v${release.versionName}", release.name)
            requests.clear()
            if (badSignature) archive = packageInfo(2, "2.0", "5678")
            else responses[asset] = { Response(apk.copyOf().apply { this[lastIndex] = (last() + 1).toByte() }) }
            fails(Problem.VERIFICATION) { repository().download(release) {} }
            assertEquals(listOf(asset), requests)
            assertTrue(folder.listFiles()!!.isEmpty())
        }
    }

    @Test fun verifiedCacheDoesNotRequireSpaceForAnotherDownload() = runBlocking {
        val release = repository().check()!!
        val file = repository().download(release) {}
        shadowOf(context.packageManager).setPackageArchiveInfo(file.path, archive)
        requests.clear()

        val fullDisk = repository(usableSpace = { 0L })
        val progress = mutableListOf<Long>()
        assertEquals(file, fullDisk.download(release) { progress += it })
        assertEquals(listOf(apk.size.toLong()), progress)
        file.writeBytes(apk.copyOf().apply { this[lastIndex] = (last() + 1).toByte() })
        fails(Problem.FILE) { fullDisk.download(release) {} }
        assertFalse(file.exists())
        assertTrue(requests.isEmpty())
    }

    @Test fun verifyMapsLocalIoToFileButKeepsKnownLengthMismatch() = runBlocking {
        val repo = repository()
        val release = repo.check()!!
        val missing = File(folder, "${release.sha256}.apk")
        requests.clear()

        fails(Problem.VERIFICATION) { repo.verify(missing, release) }
        fails(Problem.FILE) { repo.verify(missing, release.copy(size = null)) }
        val canonicalFailure = object : File(missing.path) {
            override fun getCanonicalFile(): File = throw IOException("canonical path failed")
        }
        fails(Problem.FILE) { repo.verify(canonicalFailure, release.copy(size = null)) }

        assertTrue(missing.mkdir())
        fails(Problem.FILE) { repo.verify(missing, release.copy(size = null)) }
        assertTrue(missing.delete())

        val notZip = "not a zip".toByteArray()
        val invalidRelease = release.copy(
            size = notZip.size.toLong(),
            sha256 = Hex.encode(MessageDigest.getInstance("SHA-256").digest(notZip)),
        )
        val invalid = File(folder, "${invalidRelease.sha256}.apk")
        invalid.writeBytes(notZip)
        shadowOf(context.packageManager).setPackageArchiveInfo(invalid.path, archive)
        fails(Problem.FILE) { repo.verify(invalid, invalidRelease) }
        assertTrue(requests.isEmpty())
    }

    @Test fun verifyKeepsDigestSignatureAndAbiFailureClassifications() = runBlocking {
        val repo = repository()
        val release = repo.check()!!
        val file = File(folder, "${release.sha256}.apk")
        folder.mkdirs()
        file.writeBytes(apk.copyOf().apply { this[lastIndex] = (last() + 1).toByte() })
        requests.clear()

        fails(Problem.VERIFICATION) { repo.verify(file, release) }
        file.writeBytes(apk)
        shadowOf(context.packageManager).setPackageArchiveInfo(file.path, packageInfo(2, "2.0", "5678"))
        fails(Problem.VERIFICATION) { repo.verify(file, release) }
        shadowOf(context.packageManager).setPackageArchiveInfo(file.path, archive)
        ShadowBuild.setSupportedAbis(arrayOf("x86_64"))
        fails(Problem.INCOMPATIBLE) { repo.verify(file, release) }
        assertTrue(requests.isEmpty())
    }

    @Test fun progressFailureLeavesTheVerifiedCacheIntact() = runBlocking {
        val repo = repository()
        val release = repo.check()!!
        val file = repo.download(release) {}
        shadowOf(context.packageManager).setPackageArchiveInfo(file.path, archive)
        requests.clear()

        fails(Problem.FILE) { repo.download(release) { throw IOException("Progress callback failed") } }
        assertTrue(requests.isEmpty())
        assertArrayEquals(apk, file.readBytes())
    }

    @Test fun cancellationAndLocalFileFailureDoNotSwitchSources() = runBlocking {
        val release = repository().check()!!
        val asset = release.source.asset("v${release.versionName}", release.name)
        requests.clear()
        responses[asset] = { Response(apk, stream = object : InputStream() {
            override fun read(): Int = throw CancellationException("cancelled")
        }) }
        assertTrue(runCatching { repository().download(release) {} }.exceptionOrNull() is CancellationException)
        assertEquals(listOf(asset), requests)
        assertTrue(folder.listFiles()!!.isEmpty())
        requests.clear()
        fails(Problem.FILE) {
            repository().download(release) {
                val part = folder.listFiles()!!.single()
                assertTrue(part.delete())
                assertTrue(part.mkdir()) // The output cannot be opened as a file.
            }
        }
        assertTrue(requests.isEmpty())
    }

    private fun manifest() = JSONObject().put("schemaVersion", 1).put("packageName", UpdateRepository.PACKAGE)
        .put("versionName", "2.0").put("versionCode", 2).put("minSdk", 29).put("abi", "arm64-v8a")
        .put("name", assetName).put("size", apk.size).put("sha256", sums().substringBefore("  ")).put("notes", "Changes")

    @Test fun cnbManifestUsesFixedAnonymousAssetsAndChecksVersionCode() = runBlocking {
        val cnb = UpdateRepository.cnb
        responses[cnb.latest] = { Response(manifest().toString().toByteArray()) }
        responses[cnb.asset("v2.0", assetName)] = { Response(apk) }
        val repo = repository(cnb)
        val release = repo.check()!!
        assertEquals(cnb, release.source)
        assertEquals(2L, release.versionCode)
        assertEquals(listOf(cnb.latest), requests)
        archive.longVersionCode = 3 // Same versionName, but not the advertised build.
        fails(Problem.VERIFICATION) { repo.download(release) {} }
    }

    @Test fun staleOrInvalidCnbManifestDoesNotHideGithubUpdates() = runBlocking {
        val invalid = listOf(
            manifest().put("versionName", "1.0").put("versionCode", 1).put("name", "PureBrowser-v1.0-release.apk"),
            manifest().put("versionCode", 1), manifest().put("packageName", "com.other.app"),
            manifest().put("schemaVersion", 2), manifest().put("sha256", "bad"),
            manifest().put("name", "../../bad.apk"), manifest().put("abi", "x86_64"),
            manifest().put("minSdk", 99), manifest().put("size", -1),
        )
        for (data in invalid) {
            requests.clear()
            responses[UpdateRepository.cnb.latest] = { Response(data.toString().toByteArray()) }
            assertEquals(github, repository(UpdateRepository.cnb).check()!!.source)
            assertEquals(listOf(UpdateRepository.cnb.latest, github.latest, githubSums), requests)
        }
    }

    @Test fun aStalledCnbCheckIsCancelledBeforeGithubFallback() = runBlocking {
        val cancelled = java.util.concurrent.CountDownLatch(1)
        val calls = mutableListOf<String>()
        val repo = UpdateRepository(context, newCall = { request ->
            calls += request.url.toString()
            if (request.url.toString() == UpdateRepository.cnb.latest) {
                TestCall(request, {
                    cancelled.await(10, java.util.concurrent.TimeUnit.SECONDS)
                    throw IOException("closed")
                }, { cancelled.countDown() })
            } else TestCall(request, responses.getValue(request.url.toString()))
        })
        val release = kotlinx.coroutines.withTimeout(9_000) { repo.check() }
        assertEquals(0L, cancelled.count)
        assertEquals(github, release!!.source)
        assertEquals(listOf(UpdateRepository.cnb.latest, github.latest, githubSums), calls)
    }

    @Test fun cnbRedirectedManifestHasNoAuthorizationAndRejectsArbitraryHost() = runBlocking {
        val cdn = "https://asset.cnb.cool/manifest/latest.json"
        responses[UpdateRepository.cnb.latest] = { Response(status = 302, headers = mapOf("Location" to cdn)) }
        responses[cdn] = { Response(manifest().toString().toByteArray()) }
        assertEquals(UpdateRepository.cnb, repository(UpdateRepository.cnb).check()!!.source)
        assertEquals(listOf(UpdateRepository.cnb.latest, cdn), requests)
    }

    private fun Response(
        body: ByteArray = byteArrayOf(),
        status: Int = 200,
        headers: Map<String, String> = emptyMap(),
        stream: InputStream = ByteArrayInputStream(body),
    ): okhttp3.Response = okhttp3.Response.Builder()
        .request(Request.Builder().url("https://fixture.invalid").build())
        .protocol(Protocol.HTTP_1_1).code(status).message("fixture")
        .apply { headers.forEach { (name, value) -> header(name, value) } }
        .body(object : ResponseBody() {
            private val buffered = stream.source().buffer()
            override fun contentType(): MediaType? = null
            override fun contentLength() = body.size.toLong()
            override fun source() = buffered
        }).build()
}
