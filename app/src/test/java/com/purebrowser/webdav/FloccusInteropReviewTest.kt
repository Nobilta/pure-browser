package com.purebrowser.webdav

import android.app.Application
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FloccusInteropReviewTest {
    @Test fun realFloccusCreateXbelDoctypePlainEnvelopeAndLegacySubfolderAllWork() {
        val plain = BookmarkFileParser.parse(REAL_XBEL, format = BookmarkSyncFormat.AUTO)
        assertEquals(1, plain.entries.size)
        assertEquals("RealItem", plain.entries[0].title)
        assertEquals("https://floccus.example/real?a=1&b=2", plain.entries[0].url)
        assertEquals(listOf("RealFloccus"), plain.entries[0].folderPath)

        val env = BookmarkFileParser.parse(
            ENVELOPE_JSON, format = BookmarkSyncFormat.AUTO,
            passphrase = PASSPHRASE, legacySalt = "bookmarks.xbel",
        )
        assertEquals("RealItem", env.entries[0].title)
        assertEquals("RealFloccus", env.folders.single().single())

        val legacyParsed = BookmarkFileParser.parse(
            LEGACY_SUB_B64, format = BookmarkSyncFormat.XBEL,
            passphrase = PASSPHRASE, fileName = "bookmarks.xbel", legacySalt = "sub/bookmarks.xbel",
        )
        assertEquals(1, legacyParsed.entries.size)
        assertEquals("Legacy Sub", legacyParsed.entries[0].title)

        val noDecl = REAL_XBEL.substringAfter("\n")
        assertEquals(1, BookmarkFileParser.parse(noDecl, format = BookmarkSyncFormat.AUTO).entries.size)
        // Plaintext migration with passphrase set also accepts <!DOCTYPE xbel> without <?xml and single-quoted PUBLIC.
        val singleQuoted = noDecl.replace('"', '\'')
        assertEquals(
            1,
            BookmarkFileParser.parse(singleQuoted, format = BookmarkSyncFormat.AUTO, passphrase = PASSPHRASE).entries.size,
        )

        // Decrypted Floccus payload starting with UTF-8 BOM (\uFEFF) is stripped and parsed cleanly.
        val bomPlain = "\uFEFF$REAL_XBEL".toByteArray(Charsets.UTF_8)
        val salt = "bom-salt-value"
        val iv = ByteArray(16) { (it + 7).toByte() }
        val keySpec = javax.crypto.spec.PBEKeySpec(PASSPHRASE.toCharArray(), salt.toByteArray(Charsets.UTF_8), 250_000, 256)
        val keyBytes = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(keySpec).encoded
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, javax.crypto.spec.SecretKeySpec(keyBytes, "AES"), javax.crypto.spec.GCMParameterSpec(128, iv))
        val ct = cipher.doFinal(bomPlain)
        val bomEnv = org.json.JSONObject()
            .put("ciphertext", java.util.Base64.getEncoder().encodeToString(iv + ct))
            .put("salt", salt)
            .toString()
        val parsedBom = BookmarkFileParser.parse(bomEnv, format = BookmarkSyncFormat.AUTO, passphrase = PASSPHRASE)
        assertEquals(1, parsedBom.entries.size)
        assertEquals("RealItem", parsedBom.entries[0].title)
    }

    @Test fun internalSubsetSystemDoctypeAndEntityStillRejected() {
        val payloads = listOf(
            "<!DOCTYPE xbel [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]><xbel><bookmark href=\"https://x.test\">&xxe;</bookmark></xbel>",
            "<!DOCTYPE xbel SYSTEM \"http://127.0.0.1/x.dtd\"><xbel/>",
            "<xbel><!ENTITY foo \"bar\"></xbel>",
            "<!DOCTYPE html><xbel/>",
        )
        for (bad in payloads) {
            assertThrows(BookmarkParseException::class.java) {
                BookmarkFileParser.parse(bad, format = BookmarkSyncFormat.XBEL)
            }
        }
    }

    private companion object {
        const val PASSPHRASE = "pure-browser-floccus-pass"
        const val REAL_XBEL = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<!DOCTYPE xbel PUBLIC \"+//IDN python.org//DTD XML Bookmark Exchange Language 1.0//EN//XML\" \"http://pyxml.sourceforge.net/topics/dtds/xbel.dtd\">\n<xbel version=\"1.0\">\n\n<!--- highestId :9 for Floccus bookmark sync browser extension -->\n<folder id=\"1\"><title>RealFloccus</title>\n  <bookmark id=\"8\" href=\"https://floccus.example/real?a=1&amp;b=2\"><title>RealItem</title><info><metadata owner=\"https://floccus.org\"><tag>tag1</tag></metadata></info></bookmark>\n</folder>\n</xbel>"
        const val ENVELOPE_JSON = "{\"ciphertext\":\"zxyg2FMPHze6Ubx+k3syxWUn5eFFIwUZbM+TYqVElECBeBfjVyCvbhK2nyzW60hvVWwF0NXbFk3C0EouipaKELYEUJpNhwi/OYJS6WK2qFRrgwMj+pz7yTJwGN8BtCS5MHgYoS503CazyZOjlEa5NkcqKcpMvAnS18SSh/XLbgjbkj4uxkPEVYcX1swPUafsd+3MCsEKp8IBjKCdwxiv7isx9jOxorJaZzK1G8MNzrTIx5BSIHJruIQIsKsxSphDPCj+ZM5h4/ELtGTyf82Q1Mq/jYfZqhZrbQYIZEkZ5q0RUEflllasW34E/6BQuJ3QzV2uGAsGNXIiucHZTn88wlSZSRA3N1rp39JLtyAHLfF2f+rjQ4pfv/e9IG8yjv8Rn+3aPawjSLj6Y20RXzIhIKl1TYnTvbCJQr5KJhwCihoXPbqlN+xLSjItODWgEW1vM5ycuIE3o5V1o2yNSjQp79tF4F4S3FFUx/ul8c7KG+8uPWEyxAIFSCDwSCY/ScnWv7ZLeQRKX7l2rCtc8KoF0GQPBctd866GbdVzW9gSWzej+vdo6eCdaC5soLWlwRv/2EzNJnqp9r0evVTOA65bjZteGddZyHs3DawQMLWAQhs2wMuC0F/wSR2QcaujXAixZaXfhVAyOvRxOJ9/H1kQiDrJOoW+9W25AgejWt0Huwzwv1QXV0FXGhl4fOCeIbcxKaJ993cQiiQoaqpkcOY=\",\"salt\":\"138719c4422a7e17768683b0c71e6438e6775805f35177a6a8d7ebe9bd925c73c61f5ef6813d692f1829dd34ab07390449018c622bfa3309b413aa378c7807a5\"}"
        const val LEGACY_SUB_B64 = "iQy1LSCml6XfybCVy3CZqYaWDOtFNlLxIos0O+xqBlgpjbdLMLQvAUOqttLhz4QRYhsL8WfltjhAVTKyCML7Jndz2o/hSC9gyUK+a/GtCjcLwvbMnYzPPpP4bPJp5td5yPOuCFR7qB+TanSeiwRJezWJzs02s5hAuYndVpYUtuz0GXiXbxN+9jWjdi1NGwXeYdc3H9uuDp45Q+6KMYhJVI0ywEyftmdAT96uzdHyle7zoEPEgK15XGid5sQetN/C7NWt6po85xeGC8o5KAX3z22Fe8ZYFUQ29OTbtP/achhJ171zcOhHvl4yy6eev/7SGgOl+e0wa3UNJ0RJiaiOHg1luTh97FwA4NYZ7zBpx1A2x0dmPHOhF3CPxMxA0zg6zFRb4Lvx7cE3T1sEWDJRRxl/qYs6Cae41XnKygGy2fALnMdKDf9f"
    }
}
