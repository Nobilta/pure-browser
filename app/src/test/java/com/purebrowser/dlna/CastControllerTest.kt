package com.purebrowser.dlna

import android.app.Application
import com.purebrowser.media.MediaSniffer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.advanceTimeBy
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class CastControllerTest {
    private val device = DlnaDevice("uuid:tv", "TV", null, "http://127.0.0.1/control", null)
    private val candidate = MediaSniffer.Candidate("https://example.com/video.mp4", MediaSniffer.Kind.PROGRESSIVE, "video", null)

    @Test fun hidingStopsPollingAndLateStatusCannotOverwriteTheNewSession() = runTest {
        val late = CompletableDeferred<Result<AvTransport.PlaybackStatus>>()
        var reads = 0
        val controller = CastController(RuntimeEnvironment.getApplication(), this, readStatus = {
            reads++
            if (reads == 1) kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { late.await() }
            else Result.success(AvTransport.PlaybackStatus("PLAYING"))
        }) { _, _ -> Result.success(Unit) }
        controller.cast(candidate, device) {}
        runCurrent()
        controller.setVisible(true)
        runCurrent()
        assertEquals(1, reads)
        controller.setVisible(false)
        advanceTimeBy(6_000)
        runCurrent()
        assertEquals(1, reads)
        controller.setVisible(true)
        runCurrent()
        assertEquals("PLAYING", controller.state.value.playback?.transportState)
        late.complete(Result.success(AvTransport.PlaybackStatus("STOPPED")))
        runCurrent()
        assertEquals("PLAYING", controller.state.value.playback?.transportState)
        controller.disconnect()
    }

    @Test fun remoteControlsAreSerializedAndDisconnectDoesNotSendStop() = kotlinx.coroutines.runBlocking {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress(rendererTestAddress(), 0), 0)
        val actions = java.util.concurrent.ConcurrentLinkedQueue<String>()
        server.createContext("/control") { exchange ->
            actions += exchange.requestHeaders.getFirst("SOAPACTION").substringAfter('#').trim('"')
            exchange.requestBody.close()
            Thread.sleep(40)
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }
        server.start()
        val receiver = device.copy(controlUrl = "http://${server.address.address.hostAddress}:${server.address.port}/control")
        val controller = CastController(RuntimeEnvironment.getApplication(), this) { _, _ -> Result.success(Unit) }
        try {
            controller.cast(candidate, receiver) {}
            kotlinx.coroutines.yield()
            assertEquals(receiver, controller.state.value.connected)
            controller.pause {}
            controller.resume {}
            controller.pause {}
            kotlinx.coroutines.withTimeout(5_000) {
                while (controller.state.value.isControlling) kotlinx.coroutines.delay(10)
            }
            assertEquals(listOf("Pause"), actions.toList())
            controller.disconnect()
            assertNull(controller.state.value.connected)
            assertEquals(listOf("Pause"), actions.toList())
        } finally { controller.disconnect(); server.stop(0) }
    }

    @Test fun connectionRequiresTransportAcknowledgementAndDuplicateSendsAreIgnored() = runTest {
        val response = CompletableDeferred<Result<Unit>>()
        var calls = 0
        val messages = mutableListOf<String>()
        val controller = CastController(RuntimeEnvironment.getApplication(), this) { _, _ -> calls++; response.await() }
        controller.cast(candidate, device, onResult = messages::add)
        controller.cast(candidate, device, onResult = messages::add)
        runCurrent()
        assertEquals(1, calls)
        assertTrue(controller.state.value.isCasting)
        assertNull(controller.state.value.connected)
        response.complete(Result.success(Unit))
        runCurrent()
        assertEquals(device, controller.state.value.connected)
        assertFalse(controller.state.value.isCasting)
        assertEquals(1, messages.size)
        controller.disconnect()
    }

    @Test fun failedPlaybackDoesNotClaimConnection() = runTest {
        val controller = CastController(RuntimeEnvironment.getApplication(), this) { _, _ -> Result.failure(IOException("fixture")) }
        controller.cast(candidate, device) {}
        runCurrent()
        assertNull(controller.state.value.connected)
        assertFalse(controller.state.value.isCasting)
        assertNotNull(controller.state.value.lastError)
        controller.disconnect()
    }

    @Test fun startPositionForIgnoresWhatIsNotWorthHandingOver() = runTest {
        val controller = CastController(RuntimeEnvironment.getApplication(), this) { _, _ -> Result.success(Unit) }
        // Nothing played, nothing to continue.
        assertNull(controller.startPositionFor(0.0, 3_600.0))
        assertNull(controller.startPositionFor(9.9, 3_600.0))
        assertEquals(10L, controller.startPositionFor(10.0, 3_600.0))
        // A live stream reports no duration: the renderer's own edge is the right place to be.
        assertNull(controller.startPositionFor(600.0, 0.0))
        assertNull(controller.startPositionFor(600.0, Double.NaN))
        assertNull(controller.startPositionFor(Double.POSITIVE_INFINITY, 3_600.0))
        // A position past the end (a page that changed streams) is clamped, not handed over as is.
        assertEquals(3_600L, controller.startPositionFor(99_999.0, 3_600.0))
    }

    @Test fun aCastHandsOffWhereThePhoneWas() = kotlinx.coroutines.runBlocking {
        // Both states a seek is legal in, including the one a user reaches by pausing the TV while
        // the cast is still settling.
        for (transportState in listOf("PLAYING", "PAUSED_PLAYBACK")) {
            val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress(rendererTestAddress(), 0), 0)
            val actions = java.util.concurrent.ConcurrentLinkedQueue<String>()
            val seeks = java.util.concurrent.ConcurrentLinkedQueue<String>()
            server.createContext("/control") { exchange ->
                val action = exchange.requestHeaders.getFirst("SOAPACTION").substringAfter('#').trim('"')
                val body = exchange.requestBody.readBytes().decodeToString()
                actions += action
                if (action == "Seek") seeks += body
                val response = when (action) {
                    "GetTransportInfo" -> "<CurrentTransportState>$transportState</CurrentTransportState>"
                    else -> ""
                }
                exchange.sendResponseHeaders(200, response.toByteArray().size.toLong())
                exchange.responseBody.use { it.write(response.toByteArray()) }
            }
            server.start()
            val receiver = device.copy(controlUrl = "http://${server.address.address.hostAddress}:${server.address.port}/control")
            val messages = java.util.concurrent.ConcurrentLinkedQueue<String>()
            val controller = CastController(RuntimeEnvironment.getApplication(), this) { _, _ -> Result.success(Unit) }
            try {
                controller.cast(candidate, receiver, startAtSeconds = 42) { messages += it }
                kotlinx.coroutines.withTimeout(5_000) { while (seeks.isEmpty()) kotlinx.coroutines.delay(10) }
                assertEquals(receiver, controller.state.value.connected)
                // The send itself is faked in this test (see the constructor), so what is asserted
                // here is the hand-off: it happens, and it asks for REL_TIME at the phone's position.
                assertTrue(actions.toString(), actions.contains("Seek"))
                val seek = seeks.single()
                assertTrue(seek, seek.contains("<Unit>REL_TIME</Unit>"))
                assertTrue(seek, seek.contains("<Target>00:00:42</Target>"))
                assertFalse(messages.toString(), messages.any {
                    it == RuntimeEnvironment.getApplication().getString(com.purebrowser.R.string.cast_seek_failed)
                })
            } finally { controller.disconnect(); server.stop(0) }
        }
    }

    @Test fun aRefusedStartPositionIsReportedAndTheCastStillStands() = kotlinx.coroutines.runBlocking {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress(rendererTestAddress(), 0), 0)
        server.createContext("/control") { exchange ->
            val action = exchange.requestHeaders.getFirst("SOAPACTION").substringAfter('#').trim('"')
            exchange.requestBody.close()
            if (action == "Seek") {
                val fault = "<s:Fault><detail><UPnPError><errorCode>710</errorCode>" +
                    "<errorDescription>Seek mode not supported</errorDescription></UPnPError></detail></s:Fault>"
                exchange.sendResponseHeaders(200, fault.toByteArray().size.toLong())
                exchange.responseBody.use { it.write(fault.toByteArray()) }
            } else {
                val response = if (action == "GetTransportInfo")
                    "<CurrentTransportState>PLAYING</CurrentTransportState>" else ""
                exchange.sendResponseHeaders(200, response.toByteArray().size.toLong())
                exchange.responseBody.use { it.write(response.toByteArray()) }
            }
        }
        server.start()
        val receiver = device.copy(controlUrl = "http://${server.address.address.hostAddress}:${server.address.port}/control")
        val messages = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val controller = CastController(RuntimeEnvironment.getApplication(), this) { _, _ -> Result.success(Unit) }
        try {
            controller.cast(candidate, receiver, startAtSeconds = 42) { messages += it }
            kotlinx.coroutines.withTimeout(5_000) { while (messages.none { it != null && it.contains("skip") }) kotlinx.coroutines.delay(10) }
            // Refusing to jump is not a failed cast: the stream is on the device either way.
            assertEquals(receiver, controller.state.value.connected)
            assertTrue(messages.toString(), messages.any { it == RuntimeEnvironment.getApplication()
                .getString(com.purebrowser.R.string.cast_seek_failed) })
        } finally { controller.disconnect(); server.stop(0) }
    }

    @Test fun aRendererThatNeverPlaysIsReportedRatherThanWaitedOnForever() = runTest {
        val messages = mutableListOf<String>()
        val controller = CastController(RuntimeEnvironment.getApplication(), this, readStatus = {
            Result.success(AvTransport.PlaybackStatus("TRANSITIONING"))
        }) { _, _ -> Result.success(Unit) }
        controller.cast(candidate, device, startAtSeconds = 42) { messages += it }
        advanceTimeBy(60_000)
        runCurrent()
        // The cast itself still reports, then one sentence about the start position — not a second
        // attempt that would fail the same way.
        assertEquals(messages.toString(), 2, messages.size)
        assertEquals(RuntimeEnvironment.getApplication().getString(com.purebrowser.R.string.cast_seek_failed),
            messages.last())
        controller.disconnect()
    }

    @Test fun aSkipOrASeekSaysWhyItCannotRatherThanDoingNothing() = kotlinx.coroutines.runBlocking {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress(rendererTestAddress(), 0), 0)
        val seeks = java.util.concurrent.ConcurrentLinkedQueue<String>()
        server.createContext("/control") { exchange ->
            val action = exchange.requestHeaders.getFirst("SOAPACTION").substringAfter('#').trim('"')
            val body = exchange.requestBody.readBytes().decodeToString()
            if (action == "Seek") seeks += body
            val response = when (action) {
                "GetTransportInfo" -> "<CurrentTransportState>PLAYING</CurrentTransportState>"
                "GetPositionInfo" -> "<RelTime>00:01:35</RelTime><TrackDuration>00:01:40</TrackDuration>"
                else -> ""
            }
            exchange.sendResponseHeaders(200, response.toByteArray().size.toLong())
            exchange.responseBody.use { it.write(response.toByteArray()) }
        }
        server.start()
        val receiver = device.copy(controlUrl = "http://${server.address.address.hostAddress}:${server.address.port}/control")
        val controller = CastController(RuntimeEnvironment.getApplication(), this) { _, _ -> Result.success(Unit) }
        try {
            // Without a reported position there is nothing to skip from, and silence would read as a
            // dead button.
            val silent = mutableListOf<String>()
            controller.seek(10) { silent += it }
            controller.skip(10) { silent += it }
            assertEquals(2, silent.size)
            assertTrue(silent.toString(), silent.all { it == RuntimeEnvironment.getApplication()
                .getString(com.purebrowser.R.string.cast_seek_unknown) })

            controller.cast(candidate, receiver) {}
            controller.setVisible(true)
            kotlinx.coroutines.withTimeout(5_000) { while (controller.state.value.playback?.positionSeconds != 95L) kotlinx.coroutines.delay(10) }
            assertEquals(95L, controller.state.value.playback?.positionSeconds)
            controller.skip(10) {}
            kotlinx.coroutines.withTimeout(5_000) {
                while (seeks.isEmpty() || controller.state.value.isControlling) kotlinx.coroutines.delay(10)
            }
            // 95 + 10 runs past the reported end, so the request is for the end.
            assertTrue(seeks.single(), seeks.single().contains("<Target>00:01:40</Target>"))
            assertNotNull("non-disconnect control command must not clear playback", controller.state.value.playback)
        } finally { controller.disconnect(); server.stop(0) }
    }

    @Test fun disconnectingCancelsPendingRequestsAndSuppressesLateReplies() = runTest {
        val response = CompletableDeferred<Result<Unit>>()
        var delivered = false
        val controller = CastController(RuntimeEnvironment.getApplication(), this) { _, _ -> response.await() }
        controller.cast(candidate, device) { delivered = true }
        runCurrent()
        controller.disconnect()
        response.complete(Result.success(Unit))
        runCurrent()
        assertFalse(delivered)
        assertNull(controller.state.value.connected)
        assertFalse(controller.state.value.isCasting)
    }

    @Test fun searchDeduplicatesRepeatedLocationRepliesAndRetriesOnNextSearch() = runTest {
        val fetchedLocations = mutableListOf<String>()
        var failFirst = true
        val replies = listOf(
            SsdpDiscovery.Reply("http://192.168.1.10:1400/desc.xml", "uuid:tv::upnp:rootdevice", null, "ssdp:all"),
            SsdpDiscovery.Reply("http://192.168.1.10:1400/desc.xml", "uuid:tv::MediaRenderer:1", null, "ssdp:all"),
            SsdpDiscovery.Reply("http://192.168.1.10:1400/desc.xml", "uuid:tv::AVTransport:1", null, "ssdp:all"),
            SsdpDiscovery.Reply("http://192.168.1.11:1400/desc.xml", "uuid:box::AVTransport:1", null, "ssdp:all"),
        )
        val controller = CastController(
            context = RuntimeEnvironment.getApplication(),
            scope = this,
            discover = { kotlinx.coroutines.flow.flowOf(*replies.toTypedArray()) },
            fetchDescription = { reply ->
                fetchedLocations += reply.location
                if (reply.location.contains("1.10") && failFirst) {
                    null
                } else {
                    DlnaDevice(
                        usn = reply.usn,
                        friendlyName = if (reply.location.contains("1.10")) "TV" else "Box",
                        manufacturer = null,
                        controlUrl = reply.location.replace("/desc.xml", "/av"),
                        renderingControlUrl = null,
                    )
                }
            },
        )
        controller.search()
        runCurrent()
        // Same location with 3 different USNs fetched only once in first search; distinct location still discovered.
        assertEquals(listOf("http://192.168.1.10:1400/desc.xml", "http://192.168.1.11:1400/desc.xml"), fetchedLocations)
        assertEquals(listOf("Box"), controller.state.value.devices.map { it.friendlyName })

        // Subsequent search retries the previously failed location.
        failFirst = false
        fetchedLocations.clear()
        controller.search()
        runCurrent()
        assertEquals(listOf("http://192.168.1.10:1400/desc.xml", "http://192.168.1.11:1400/desc.xml"), fetchedLocations)
        assertEquals(listOf("Box", "TV"), controller.state.value.devices.map { it.friendlyName })
        controller.cancel()
    }

    @Test fun pauseDuringHandOffKeepsPauseAndSeeksOnceToTheOriginalPosition() = kotlinx.coroutines.runBlocking {
        val receiver = DelayedReceiver()
        val controller = CastController(RuntimeEnvironment.getApplication(), this) { _, _ -> Result.success(Unit) }
        val messages = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val seekFailed = RuntimeEnvironment.getApplication().getString(com.purebrowser.R.string.cast_seek_failed)
        try {
            receiver.state = "TRANSITIONING"
            receiver.statusDelayMillis = 80
            controller.cast(candidate, receiver.device, startAtSeconds = 42) { messages += it }
            awaitTrue { controller.state.value.connected == receiver.device && !controller.state.value.isCasting &&
                receiver.actions.contains("GetTransportInfo") }

            controller.pause {}
            awaitTrue { receiver.state == "PAUSED_PLAYBACK" && !controller.state.value.isControlling }
            awaitTrue { receiver.seeks.isNotEmpty() }
            kotlinx.coroutines.delay(1_000)

            assertEquals(listOf("00:00:42"), receiver.seeks.toList())
            assertTrue(receiver.actions.indexOf("Pause") in 0 until receiver.actions.indexOf("Seek"))
            assertFalse(receiver.actions.contains("Play"))
            assertEquals("PAUSED_PLAYBACK", receiver.state)
            assertEquals(null, controller.state.value.lastError)
            assertFalse(messages.contains(seekFailed))
        } finally { controller.disconnect(); receiver.close() }
    }

    @Test fun volumeAndResumeDuringHandOffDoNotCancelTheStartPosition() = kotlinx.coroutines.runBlocking {
        val receiver = DelayedReceiver()
        val controller = CastController(RuntimeEnvironment.getApplication(), this) { _, _ -> Result.success(Unit) }
        try {
            receiver.state = "TRANSITIONING"
            receiver.statusDelayMillis = 80
            controller.cast(candidate, receiver.device, startAtSeconds = 42) {}
            awaitTrue { controller.state.value.connected == receiver.device && !controller.state.value.isCasting &&
                receiver.actions.contains("GetTransportInfo") }

            // Volume and play commands run while the renderer is still settling, so the
            // hand-off seek can only happen after both remote controls have completed.
            controller.setVolume(20) {}
            awaitTrue { !controller.state.value.isControlling && receiver.actions.contains("SetVolume") }
            assertTrue(receiver.seeks.isEmpty())
            controller.resume {}
            awaitTrue { !controller.state.value.isControlling && receiver.state == "PLAYING" }
            awaitTrue { receiver.seeks.isNotEmpty() }
            kotlinx.coroutines.delay(1_000)

            assertEquals(listOf("00:00:42"), receiver.seeks.toList())
            assertTrue(receiver.actions.indexOf("SetVolume") in 0 until receiver.actions.indexOf("Seek"))
            assertTrue(receiver.actions.indexOf("Play") in 0 until receiver.actions.indexOf("Seek"))
            assertNull(controller.state.value.lastError)
        } finally { controller.disconnect(); receiver.close() }
    }

    @Test fun anExplicitSeekDuringHandOffCancelsTheOldStartPosition() = kotlinx.coroutines.runBlocking {
        val receiver = DelayedReceiver()
        val controller = CastController(RuntimeEnvironment.getApplication(), this) { _, _ -> Result.success(Unit) }
        try {
            receiver.state = "TRANSITIONING"
            controller.cast(candidate, receiver.device, startAtSeconds = 42) {}
            controller.setVisible(true)
            awaitTrue { controller.state.value.connected == receiver.device && !controller.state.value.isCasting &&
                controller.state.value.playback?.durationSeconds == 100L && receiver.actions.contains("GetTransportInfo") }

            controller.seek(80) {}
            awaitTrue { receiver.seeks.toList() == listOf("00:01:20") && !controller.state.value.isControlling }
            receiver.state = "PLAYING"
            kotlinx.coroutines.delay(2_500)

            assertEquals(listOf("00:01:20"), receiver.seeks.toList())
        } finally { controller.disconnect(); receiver.close() }
    }

    @Test fun aFailedVolumeDuringHandOffStillReportsFailureWithoutCancellingHandOff() = kotlinx.coroutines.runBlocking {
        val receiver = DelayedReceiver()
        val controller = CastController(RuntimeEnvironment.getApplication(), this) { _, _ -> Result.success(Unit) }
        val messages = java.util.concurrent.ConcurrentLinkedQueue<String>()
        try {
            receiver.state = "TRANSITIONING"
            controller.cast(candidate, receiver.device, startAtSeconds = 42) {}
            awaitTrue { controller.state.value.connected == receiver.device && !controller.state.value.isCasting }
            receiver.volumeFailure = true
            controller.setVolume(35) { messages += it }
            val expectedError = RuntimeEnvironment.getApplication().getString(com.purebrowser.R.string.cast_control_failed)
            awaitTrue { messages.contains(expectedError) && !controller.state.value.isControlling }
            assertEquals(expectedError, controller.state.value.lastError)

            receiver.volumeFailure = false
            receiver.state = "PLAYING"
            awaitTrue { receiver.seeks.isNotEmpty() }
            assertEquals(listOf("00:00:42"), receiver.seeks.toList())
        } finally { controller.disconnect(); receiver.close() }
    }

    @Test fun stopOrDisconnectDuringHandOffCancelsTheOldStartPosition() = kotlinx.coroutines.runBlocking {
        for (useStop in listOf(true, false)) {
            val receiver = DelayedReceiver()
            val controller = CastController(RuntimeEnvironment.getApplication(), this) { _, _ -> Result.success(Unit) }
            try {
                receiver.state = "TRANSITIONING"
                controller.cast(candidate, receiver.device, startAtSeconds = 42) {}
                awaitTrue { controller.state.value.connected == receiver.device && !controller.state.value.isCasting &&
                    receiver.actions.contains("GetTransportInfo") }

                if (useStop) controller.stop {} else controller.disconnect()
                awaitTrue { controller.state.value.connected == null }
                receiver.state = "PLAYING"
                kotlinx.coroutines.delay(2_000)

                assertTrue(receiver.seeks.toString(), receiver.seeks.isEmpty())
            } finally { controller.disconnect(); receiver.close() }
        }
    }

    private suspend fun awaitTrue(condition: () -> Boolean) {
        kotlinx.coroutines.withTimeout(5_000) { while (!condition()) kotlinx.coroutines.delay(20) }
    }

    private class DelayedReceiver {
        private val httpServer = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress(rendererTestAddress(), 0), 0)
        private val executor = java.util.concurrent.Executors.newCachedThreadPool()
        private val baseUrl = "http://${httpServer.address.address.hostAddress}:${httpServer.address.port}"
        val device = DlnaDevice("uuid:tv", "TV", null, "$baseUrl/control", "$baseUrl/control")
        val actions = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val seeks = java.util.concurrent.ConcurrentLinkedQueue<String>()
        @Volatile var state: String = "TRANSITIONING"
        @Volatile var statusDelayMillis: Long = 0L
        @Volatile var volumeFailure: Boolean = false

        init {
            httpServer.executor = executor
            httpServer.createContext("/control") { exchange ->
                try {
                    val action = exchange.requestHeaders.getFirst("SOAPACTION").substringAfter('#').trim('"')
                    val body = exchange.requestBody.readBytes().decodeToString()
                    actions += action
                    if (action == "GetTransportInfo" && statusDelayMillis > 0) Thread.sleep(statusDelayMillis)
                    val response = when (action) {
                        "GetTransportInfo" -> "<CurrentTransportState>$state</CurrentTransportState>"
                        "GetPositionInfo" -> "<RelTime>00:00:10</RelTime><TrackDuration>00:01:40</TrackDuration>"
                        "GetVolume" -> "<CurrentVolume>30</CurrentVolume>"
                        "Pause" -> { state = "PAUSED_PLAYBACK"; "" }
                        "Play" -> { state = "PLAYING"; "" }
                        "Stop" -> { state = "STOPPED"; "" }
                        "Seek" -> {
                            seeks += body.substringAfter("<Target>").substringBefore("</Target>")
                            ""
                        }
                        else -> ""
                    }
                    if (action == "SetVolume" && volumeFailure) {
                        val fault = "<s:Fault><detail><UPnPError><errorCode>501</errorCode>" +
                            "<errorDescription>Action Failed</errorDescription></UPnPError></detail></s:Fault>"
                        exchange.sendResponseHeaders(200, fault.toByteArray().size.toLong())
                        exchange.responseBody.use { it.write(fault.toByteArray()) }
                    } else {
                        exchange.sendResponseHeaders(200, response.toByteArray().size.toLong())
                        exchange.responseBody.use { it.write(response.toByteArray()) }
                    }
                } finally {
                    exchange.close()
                }
            }
            httpServer.start()
        }

        fun close() {
            httpServer.stop(0)
            executor.shutdownNow()
        }
    }
}
