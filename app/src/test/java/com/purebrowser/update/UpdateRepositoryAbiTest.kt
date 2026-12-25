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
import kotlinx.coroutines.runBlocking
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
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.ResponseBody
import okio.buffer
import okio.source

/**
 * A cached package that verifies as incompatible for this device must surface that verdict.
 * Remember the verdict across repository recreation without keeping the unusable package.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class UpdateRepositoryAbiTest {
    private val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
        override fun getApplicationContext(): Context = this
        override fun getPackageName() = UpdateRepository.PACKAGE
    }
    private val folder get() = File(context.cacheDir, "updates")
    private val requests = mutableListOf<String>()
    private val responses = mutableMapOf<String, () -> okhttp3.Response>()
    private val github = UpdateRepository.github
    private val assetName = "PureBrowser-v2.0-release.apk"
    private lateinit var archive: PackageInfo
    private lateinit var apk: ByteArray

    @Before fun reset() {
        context.getSharedPreferences("app_updates", Context.MODE_PRIVATE).edit().clear().commit()
        folder.deleteRecursively()
        requests.clear()
        responses.clear()
        ShadowBuild.setSupportedAbis(arrayOf("arm64-v8a"))
        shadowOf(context.packageManager).installPackage(packageInfo(1, "1.0"))
        archive = packageInfo(2, "2.0")
        // Every other check passes; only the native library directory names an ABI this device lacks.
        apk = packageBytes("x86_64")
        responses[github.latest] = { Response(latest().toByteArray()) }
        responses[github.asset("v2.0", "SHA256SUMS")] = { Response(sums().toByteArray()) }
        responses[github.asset("v2.0", assetName)] = { Response(apk) }
    }

    private fun packageBytes(abi: String) = ByteArrayOutputStream().also { bytes ->
        ZipOutputStream(bytes).use { zip ->
            zip.setLevel(0)
            zip.putNextEntry(ZipEntry("lib/$abi/libfixture.so").apply { time = 0 })
            zip.write(ByteArray(200_000) { (it % 251).toByte() })
            zip.closeEntry()
        }
    }.toByteArray()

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

    private fun latest() = JSONObject()
        .put("tag_name", "v2.0").put("prerelease", false).put("body", "Changes")
        .put("assets", JSONArray().put(JSONObject().put("name", assetName).put("size", apk.size))).toString()

    private fun sums() = Hex.encode(MessageDigest.getInstance("SHA-256").digest(apk)) + "  " + assetName

    private fun repository() = UpdateRepository(context, mirror = null, newCall = { request ->
        val url = request.url.toString()
        requests += url
        folder.listFiles()?.filter { it.extension == "part" }?.forEach {
            shadowOf(context.packageManager).setPackageArchiveInfo(it.path, archive)
        }
        TestCall(request, responses.getValue(url))
    })

    private suspend fun failsIncompatible(action: suspend () -> Unit) {
        val error = runCatching { action() }.exceptionOrNull()
        assertTrue("Expected INCOMPATIBLE, got $error", error is UpdateRepository.Failure)
        assertEquals(Problem.INCOMPATIBLE, (error as UpdateRepository.Failure).problem)
    }

    private class TestCall(private val request: Request, private val response: () -> okhttp3.Response) : Call {
        private var cancelled = false
        override fun <T : Any> tag(type: kotlin.reflect.KClass<T>): T? = null
        override fun <T> tag(type: Class<out T>): T? = null
        override fun <T : Any> tag(type: kotlin.reflect.KClass<T>, computeIfAbsent: () -> T): T = computeIfAbsent()
        override fun <T : Any> tag(type: Class<T>, computeIfAbsent: () -> T): T = computeIfAbsent()
        override fun request() = request
        override fun execute() = response()
        override fun enqueue(responseCallback: Callback) = error("Synchronous request expected")
        override fun cancel() { cancelled = true }
        override fun isExecuted() = true
        override fun isCanceled() = cancelled
        override fun timeout() = okio.Timeout.NONE
        override fun clone(): Call = TestCall(request, response)
    }

    @Test fun anIncompatibleCachedPackageSurfacesInsteadOfBeingFetchedAgain() = runBlocking {
        val repo = repository()
        val release = repo.check()!!
        val cached = File(folder, "${release.sha256}.apk")
        folder.mkdirs()
        cached.writeBytes(apk)
        shadowOf(context.packageManager).setPackageArchiveInfo(cached.path, archive)
        requests.clear()

        failsIncompatible { repo.download(release) {} }
        assertFalse(cached.exists())
        failsIncompatible { repository().download(release) {} }
        assertTrue(requests.isEmpty())
    }

    @Test fun anIncompatibleDownloadIsNotFetchedAgainWithAnEmptyFileCache() = runBlocking {
        val repo = repository()
        val release = repo.check()!!
        requests.clear()
        val asset = github.asset("v2.0", assetName)

        failsIncompatible { repo.download(release) {} }
        assertEquals(listOf(asset), requests)
        assertTrue(folder.listFiles()!!.isEmpty())

        failsIncompatible { repo.download(release) {} }
        assertEquals(listOf(asset), requests)
        assertTrue(folder.listFiles()!!.isEmpty())

        val restarted = repository()
        failsIncompatible { restarted.download(release) {} }
        failsIncompatible { restarted.check() }
        assertEquals(1, requests.count { it == asset })
    }

    @Test fun aCorrectedDigestForTheSameVersionCanBeOfferedAndDownloaded() = runBlocking {
        val repo = repository()
        val release = repo.check()!!
        failsIncompatible { repo.download(release) {} }
        apk = packageBytes("arm64-v8a")
        val restarted = repository()
        val replacement = restarted.check()!!
        assertNotEquals(release.sha256, replacement.sha256)
        assertArrayEquals(apk, restarted.download(replacement) {}.readBytes())
    }

    @Test fun aSignatureFailureCannotBeRememberedAsAnAbiMismatch() = runBlocking {
        val repo = repository()
        val release = repo.check()!!
        archive = packageInfo(2, "2.0", "5678")
        val error = runCatching { repo.download(release) {} }.exceptionOrNull()
        assertEquals(Problem.VERIFICATION, (error as UpdateRepository.Failure).problem)
        archive = packageInfo(2, "2.0")
        val restarted = repository()
        assertEquals(release, restarted.check())
        failsIncompatible { restarted.download(release) {} }
        assertEquals(2, requests.count { it == github.asset("v2.0", assetName) })
    }

    @Test fun aDifferentVersionDoesNotReuseTheIncompatibleResult() = runBlocking {
        val repo = repository()
        val release = repo.check()!!
        requests.clear()
        failsIncompatible { repo.download(release) {} }
        requests.clear()

        val next = release.copy(versionName = "2.1")
        archive = packageInfo(2, "2.1")
        val asset = github.asset("v2.1", assetName)
        responses[asset] = { Response(apk) }
        failsIncompatible { repo.download(next) {} }
        assertEquals(listOf(asset), requests)
        assertTrue(folder.listFiles()!!.isEmpty())
    }

    @Test fun aDifferentSupportedAbiSetDoesNotReuseTheIncompatibleResult() = runBlocking {
        val repo = repository()
        val release = repo.check()!!
        requests.clear()
        failsIncompatible { repo.download(release) {} }
        requests.clear()

        ShadowBuild.setSupportedAbis(arrayOf("x86_64"))
        val file = repo.download(release) {}
        assertEquals(listOf(github.asset("v2.0", assetName)), requests)
        assertArrayEquals(apk, file.readBytes())
        assertEquals(listOf(file), folder.listFiles()!!.toList())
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
