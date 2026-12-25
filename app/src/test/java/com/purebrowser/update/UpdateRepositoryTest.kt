package com.purebrowser.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Metadata and URL validation. UpdateRepositoryTransferTest covers source selection,
 * interrupted transfers, cancellation, and package verification through the repository.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UpdateRepositoryTest {

    @Test fun versionOrderUsesNumericComponents() {
        assertTrue(UpdateRepository.compareVersions("1.10.0", "1.9.2") > 0)
        assertEquals(0, UpdateRepository.compareVersions("1.0", "1.0.0"))
        for (invalid in listOf("../1.0", "1.0-alpha", "v1.0", "1.0.0.0", "01.0")) {
            assertTrue(runCatching { UpdateRepository.compareVersions(invalid, "1.0") }.isFailure)
        }
    }

    @Test fun checksumsRequireOneExactApkName() {
        val hash = "a".repeat(64)
        val line = "$hash  app.apk"
        assertEquals(hash, UpdateRepository.checksum("$line\n", "app.apk"))
        for (invalid in listOf("$line\n$line", "$line.bak", "bad  app.apk")) {
            assertTrue(runCatching { UpdateRepository.checksum(invalid, "app.apk") }.isFailure)
        }
    }

    @Test
    fun onlyTheAppsOwnHttpsHostsAreSafeToFetch() {
        val safe = listOf(
            "https://cnb.cool/pure-browser/pure-browser-release/-/releases/download/v1.0/a.apk",
            "https://asset.cnb.cool/attach/1/a.apk",
            "https://github.com/Nobilta/pure-browser/releases/download/v0.13/a.apk",
            "https://release-assets.githubusercontent.com/github-production-release-asset/1/2",
            "https://objects.githubusercontent.com/x",
        )
        for (value in safe) assertTrue(value, UpdateRepository.safeUrl(value))

        val unsafe = listOf(
            "http://github.com/Nobilta/pure-browser/releases/download/v0.13/a.apk",
            "https://evil.example/a.apk",
            // A host that merely ends with an allowed name must not pass.
            "https://github.com.evil.example/a.apk",
            "https://cnb.cool.evil.example/a.apk",
            "https://asset.cnb.cool.evil.example/a.apk",
            // Credentials in the authority are a classic way to disguise the real host.
            "https://github.com@evil.example/a.apk",
            "https://user:pass@github.com/a.apk",
            "https://github.com:8443/a.apk",
            "https://github.com/a.apk#fragment",
            "file:///etc/passwd",
            "javascript:alert(1)",
            "https://" + "a".repeat(20_000) + ".github.com/",
        )
        for (value in unsafe) assertFalse(value, UpdateRepository.safeUrl(value))
    }
}
