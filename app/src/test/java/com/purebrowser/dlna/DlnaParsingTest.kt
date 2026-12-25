package com.purebrowser.dlna

import android.app.Application
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Parser-only tests; no multicast socket or physical renderer is needed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DlnaParsingTest {

    @Test fun rootUrlBaseResolvesRelativeTransportAndVolumeEndpoints() {
        val reply = SsdpDiscovery.Reply("http://192.168.1.10:1400/xml/device.xml", "uuid:test", null, "ssdp:all")
        fun document(base: String) = """<root>$base<device><serviceList>
            <service><serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType><controlURL>control/av</controlURL></service>
            <service><serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType><controlURL>control/rc</controlURL></service>
            </serviceList></device></root>"""
        val device = DeviceDescription.parse(document("<URLBase>http://192.168.1.10:1400/</URLBase>"), reply)!!
        assertEquals("http://192.168.1.10:1400/control/av", device.controlUrl)
        assertEquals("http://192.168.1.10:1400/control/rc", device.renderingControlUrl)
        assertEquals("http://192.168.1.10:1400/xml/control/av", DeviceDescription.parse(document(""), reply)?.controlUrl)
    }

    @Test
    fun `ssdp parser accepts only http urls with a host`() {
        val reply = SsdpDiscovery.parse(
            "HTTP/1.1 200 OK\r\n" +
                "LOCATION: http://192.168.1.10:1400/device.xml\r\n" +
                "USN: uuid:renderer-1\r\n" +
                "ST: urn:schemas-upnp-org:service:AVTransport:1\r\n\r\n",
        )
        assertEquals("uuid:renderer-1", reply?.usn)
        assertEquals("http://192.168.1.10:1400/device.xml", reply?.location)

        assertNull(
            SsdpDiscovery.parse(
                "HTTP/1.1 200 OK\r\nLOCATION: javascript:alert(1)\r\n" +
                    "ST: ssdp:all\r\n\r\n",
            ),
        )
    }

    @Test
    fun `ssdp parser normalizes mixed case headers under Turkish locale`() {
        val old = Locale.getDefault()
        Locale.setDefault(Locale("tr", "TR"))
        try {
            val notify = SsdpDiscovery.parse(
                "notify * HTTP/1.1\r\n" +
                    "lOcAtIoN: http://192.168.1.10:1400/device.xml\r\n" +
                    "usn: uuid:renderer-tr\r\n" +
                    "st: ssdp:all\r\n\r\n",
            )
            assertEquals("http://192.168.1.10:1400/device.xml", notify?.location)
            assertEquals("uuid:renderer-tr", notify?.usn)
            assertEquals("ssdp:all", notify?.searchTarget)
            val http = SsdpDiscovery.parse(
                "HTTP/1.1 200 OK\r\nLocation: http://192.168.1.11:1400/device.xml\r\nST: ssdp:all\r\n\r\n",
            )
            assertEquals("http://192.168.1.11:1400/device.xml", http?.location)
        } finally {
            Locale.setDefault(old)
        }
    }

    @Test
    fun `device description resolves safe control urls`() {
        val reply = SsdpDiscovery.Reply(
            location = "http://192.168.1.10:1400/device.xml",
            usn = "uuid:renderer-1",
            server = null,
            searchTarget = "ssdp:all",
        )
        val xml = """
            <root><device>
              <friendlyName>Living Room</friendlyName>
              <manufacturer>Example</manufacturer>
              <serviceList>
                <service><serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType><controlURL>/upnp/control/av</controlURL></service>
                <service><serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType><controlURL>/upnp/control/rc</controlURL></service>
              </serviceList>
              <deviceList><device><friendlyName>Embedded receiver</friendlyName></device></deviceList>
            </device></root>
        """.trimIndent()

        val device = DeviceDescription.parse(xml, reply)
        assertEquals("Living Room", device?.friendlyName)
        assertEquals("http://192.168.1.10:1400/upnp/control/av", device?.controlUrl)
        assertEquals("http://192.168.1.10:1400/upnp/control/rc", device?.renderingControlUrl)
        assertTrue(DeviceDescription.absolute(reply.location, "/upnp/control/av")!!.startsWith("http://"))
        assertNull(DeviceDescription.absolute(reply.location, "ftp://example.com/control"))
    }

    @Test
    fun `device description handles xml namespace prefixes and nested devices`() {
        val reply = SsdpDiscovery.Reply(
            location = "http://192.168.1.20:8080/desc.xml",
            usn = "uuid:prefixed-tv",
            server = null,
            searchTarget = "ssdp:all",
        )
        val xml = """
            <d:root xmlns:d="urn:schemas-upnp-org:device-1-0">
              <d:URLBase>http://192.168.1.20:8080/</d:URLBase>
              <d:device>
                <d:friendlyName>Prefixed TV</d:friendlyName>
                <d:manufacturer>Acme</d:manufacturer>
                <d:serviceList>
                  <d:service>
                    <d:serviceType>urn:schemas-upnp-org:service:AVTransport:1</d:serviceType>
                    <d:controlURL>upnp/av</d:controlURL>
                  </d:service>
                  <d:service>
                    <d:serviceType>urn:schemas-upnp-org:service:RenderingControl:1</d:serviceType>
                    <d:controlURL>upnp/rc</d:controlURL>
                  </d:service>
                </d:serviceList>
                <d:deviceList><d:device><d:friendlyName>Child</d:friendlyName></d:device></d:deviceList>
              </d:device>
            </d:root>
        """.trimIndent()
        val device = DeviceDescription.parse(xml, reply)
        assertEquals("Prefixed TV", device?.friendlyName)
        assertEquals("Acme", device?.manufacturer)
        assertEquals("http://192.168.1.20:8080/upnp/av", device?.controlUrl)
        assertEquals("http://192.168.1.20:8080/upnp/rc", device?.renderingControlUrl)
    }
}
