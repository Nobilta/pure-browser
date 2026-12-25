package com.purebrowser.validation

import android.app.Instrumentation
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.purebrowser.MainActivity
import com.purebrowser.ui.shell.BrowserBottomSheet
import com.purebrowser.ui.shell.BrowserSheetHeader
import com.purebrowser.ui.shell.BrowserSheetHost
import com.purebrowser.ui.shell.BrowserSheetNavigation
import com.purebrowser.ui.shell.CombinedBrowserToolbar
import com.purebrowser.ui.shell.SwipeDismissSnackbarHost
import com.purebrowser.ui.shell.browserSheetDismiss
import com.purebrowser.ui.theme.PureBrowserTheme
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject

/**
 * Real sheet-host interruption and snackbar touch continuity, using production components.
 *
 * The sheet's own entrance, exit and drag settle belong to Material 3's `ModalBottomSheet`, so
 * these checks read what is observable from outside it — the position the surface is drawn at,
 * frame by frame — instead of a progress value the app no longer owns.
 */
internal class MotionInstrumentation(private val runner: Instrumentation, private val animationScale: String) {
    private val message = "Motion fixture"
    private val samples = JSONArray()
    private val samplingCost = JSONArray()
    private var samplingGaps = 0
    private val undersampledStages = linkedSetOf<String>()
    private fun shell(command: String) = runner.uiAutomation.executeShellCommand(command).use {
        android.os.ParcelFileDescriptor.AutoCloseInputStream(it).bufferedReader().readText().trim()
    }
    private fun rect(): Rect? {
        fun find(node: AccessibilityNodeInfo?): Rect? {
            if (node == null) return null
            if (node.text?.toString() == message) {
                // A graphics-layer translation need not emit a text/accessibility change event.
                node.refresh()
                return Rect().also(node::getBoundsInScreen)
            }
            for (i in 0 until node.childCount) find(node.getChild(i))?.let { return it }
            return null
        }
        return find(runner.uiAutomation.rootInActiveWindow)
    }
    private fun waitFor(test: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 6_000
        while (!test()) { check(SystemClock.uptimeMillis() < end) { "Motion did not settle" }; Thread.sleep(25) }
    }
    private fun nodes(): List<AccessibilityNodeInfo> {
        val found = mutableListOf<AccessibilityNodeInfo>()
        fun collect(node: AccessibilityNodeInfo?) {
            if (node == null) return
            found += node
            for (i in 0 until node.childCount) collect(node.getChild(i))
        }
        collect(runner.uiAutomation.rootInActiveWindow)
        return found
    }

    private fun checkDockEditor(screen: MainActivity) {
        val completed = CompletableDeferred<Unit>()
        val editing = mutableStateOf(false)
        var address = androidx.compose.ui.geometry.Rect.Zero
        var dockWidth = 0
        val density = screen.resources.displayMetrics.density
        runner.runOnMainSync {
            screen.setContent { PureBrowserTheme {
                Box(Modifier.fillMaxSize().onGloballyPositioned { dockWidth = it.size.width }, contentAlignment = Alignment.BottomCenter) {
                    CombinedBrowserToolbar(true, true, {}, {}, {}, {}, {}, 1, {}, isEditing = editing.value) {
                        Box(Modifier.fillMaxWidth().height(48.dp).onGloballyPositioned { address = it.boundsInRoot() })
                    }
                }
                LaunchedEffect(Unit) {
                    // Flat buffers while sampling; the JSON is built after the measurement.
                    val dockTimes = ArrayList<Long>()
                    val dockLeft = ArrayList<Float>()
                    val dockRight = ArrayList<Float>()
                    val dockEditing = ArrayList<Boolean>()
                    fun flushDock() {
                        for (index in dockTimes.indices) samples.put(JSONObject().put("event", "dock-editor")
                            .put("frameTimeNanos", dockTimes[index]).put("editing", dockEditing[index])
                            .put("left", dockLeft[index] / density).put("right", dockRight[index] / density))
                        dockTimes.clear(); dockLeft.clear(); dockRight.clear(); dockEditing.clear()
                    }
                    try {
                        withTimeout(8_000L * animationScale.toInt()) {
                            while (address.width == 0f) withFrameNanos { }
                            val initial = address
                            var previous = initial
                            var previousTime = 0L
                            suspend fun frame() {
                                val time = withFrameNanos { it }
                                val current = address
                                dockTimes.add(time); dockLeft.add(current.left); dockRight.add(current.right)
                                dockEditing.add(editing.value)
                                if (previousTime != 0L) {
                                    val elapsed = time - previousTime
                                    if (elapsed > 34_000_000L) { samplingGaps++; undersampledStages += "dock-editor" }
                                    // Two frames can share one timestamp; nothing elapsed, so there
                                    // is no travel to bound.
                                    else if (elapsed > 0L) {
                                        val frames = elapsed / 16_666_667f
                                        check(kotlin.math.abs(current.left - previous.left) < 20 * density * frames &&
                                            kotlin.math.abs(current.right - previous.right) < 35 * density * frames) {
                                            "Dock editor jumped: $previous -> $current in ${elapsed}ns"
                                        }
                                    }
                                }
                                previous = current; previousTime = time
                            }
                            // Reverse only after observing real travel, then finish both endpoints.
                            editing.value = true
                            while (address.left >= initial.left - 10 * density) frame()
                            check(address.left > 20 * density) { "Editor skipped its intermediate frames" }
                            editing.value = false
                            while (address.left < initial.left - density) frame()
                            editing.value = true
                            while (kotlin.math.abs(address.left / density - 18f) > .5f) frame()
                            // Include the spring tail: negative padding used to crash after arriving.
                            repeat(40 * animationScale.toInt()) { frame() }
                            check(kotlin.math.abs(address.left / density - 18f) <= .5f)
                            check(kotlin.math.abs((dockWidth - address.right) / density - 18f) <= .5f)
                            editing.value = false
                            repeat(60 * animationScale.toInt()) { frame() }
                            check(kotlin.math.abs(address.left - initial.left) <= density)
                            check(kotlin.math.abs(address.right - initial.right) <= density)
                        }
                        flushDock()
                        completed.complete(Unit)
                    } catch (error: Throwable) { flushDock(); completed.completeExceptionally(error) }
                }
            } }
        }
        runBlocking { withTimeout(12_000L * animationScale.toInt()) { completed.await() } }
    }

    /**
     * Reverse a moving sheet on an observed frame and record the whole movement.
     *
     * The surface is followed through its drawn position, so a reversal that restarted the
     * movement, or that tore the window down and built another one, shows up as a jump or as a
     * different view.
     */
    private fun checkSheetReversals(screen: MainActivity) {
        val completed = CompletableDeferred<Unit>()
        val navigation = BrowserSheetNavigation()
        var windowView: android.view.View? = null
        var coordinates: LayoutCoordinates? = null
        runner.runOnMainSync {
            screen.setContent { PureBrowserTheme {
                Box(Modifier.fillMaxSize())
                BrowserSheetHost(navigation, onDismissStack = navigation::clear) { owner ->
                    val view = LocalView.current
                    SideEffect { windowView = view }
                    BrowserBottomSheet(
                        onDismissRequest = { navigation.back(owner) },
                        modifier = Modifier.onGloballyPositioned { coordinates = it },
                    ) {
                        DisposableEffect(Unit) { onDispose { coordinates = null } }
                        Box(Modifier.fillMaxWidth().height(320.dp), contentAlignment = Alignment.Center) {
                            Text("Sheet motion fixture")
                        }
                    }
                }
                LaunchedEffect(Unit) {
                    try {
                        val density = screen.resources.displayMetrics.density
                        val scale = animationScale.toInt()
                        fun top(): Float? = coordinates?.takeIf { it.isAttached }?.localToWindow(Offset.Zero)?.y
                        suspend fun frame() = withFrameNanos { it }
                        var lastFrameTime = 0L
                        var lastFrameTop: Float? = null
                        var lastFrameVelocity = 0f
                        var stillFrames = 0
                        var openTop = 0f
                        suspend fun awaitFrame(): Long {
                            val time = frame()
                            val current = top()
                            if (lastFrameTime != 0L && current != null && lastFrameTop != null && time > lastFrameTime) {
                                lastFrameVelocity = (current - lastFrameTop!!) / ((time - lastFrameTime) / 1_000_000_000f)
                                stillFrames = if (current == lastFrameTop) stillFrames + 1 else 0
                            }
                            lastFrameTime = time
                            lastFrameTop = current
                            return time
                        }
                        val hiddenTop = screen.resources.displayMetrics.heightPixels.toFloat()
                        // A reversal keeps the velocity it already had: travel along that momentum is
                        // bounded by the momentum plus the per-frame share of the sheet height, and
                        // travel against it only by that share.
                        fun withinLimit(sheetHeight: Float, seconds: Float, carried: Float, delta: Float): Boolean {
                            val share = sheetHeight * (seconds * 20f).coerceAtMost(.5f)
                            return if (delta * carried >= 0f) kotlin.math.abs(delta) <= kotlin.math.abs(carried) * seconds + share
                            else kotlin.math.abs(delta) <= share
                        }
                        // Failing controls: the criterion has to keep rejecting a static teleport, a
                        // teleport that keeps the recorded momentum and travel against it, while the
                        // recorded normal reversal still passes.
                        val recorded = 10_020f
                        check(runCatching { check(withinLimit(840f, .0333f, 0f, 486f)) }.isFailure) {
                            "The jump criterion no longer detects a static restart"
                        }
                        check(runCatching { check(withinLimit(898f, .0333f, recorded, 2_000f)) }.isFailure) {
                            "The jump criterion no longer detects a teleport that keeps its momentum"
                        }
                        check(runCatching { check(withinLimit(898f, .0333f, recorded, -700f)) }.isFailure) {
                            "The jump criterion no longer detects travel against the carried momentum"
                        }
                        check(withinLimit(898f, .0333f, recorded, 486f)) {
                            "The recorded reversal no longer passes the criterion"
                        }
                        // Samples derived from the real threshold, so the control does not depend on
                        // the screen height: the endpoint itself passes, one pixel short fails.
                        fun closeEndpointReached(last: Float) = last >= hiddenTop - 80 * density
                        check(closeEndpointReached(hiddenTop)) { "The close endpoint criterion rejects the endpoint itself" }
                        check(!closeEndpointReached(hiddenTop - 81 * density)) {
                            "The close endpoint criterion no longer detects an early disappearance"
                        }
                        // Per-frame samples stay in flat buffers while sampling; the JSON is built
                        // afterwards so the measurement itself does not drop frames.
                        val frameEvents = ArrayList<String>()
                        val frameTimes = ArrayList<Long>()
                        val framePositions = ArrayList<Float>()
                        fun flushFrames() {
                            for (index in frameEvents.indices) samples.put(JSONObject()
                                .put("event", frameEvents[index]).put("frameTimeNanos", frameTimes[index])
                                .put("position", framePositions[index] / density))
                            frameEvents.clear(); frameTimes.clear(); framePositions.clear()
                        }
                        suspend fun until(stage: String, predicate: () -> Boolean) {
                            try {
                                withTimeout(8_000L * scale) { while (!predicate()) awaitFrame() }
                            } catch (error: kotlinx.coroutines.TimeoutCancellationException) {
                                samples.put(JSONObject().put("event", "timeout").put("stage", stage)
                                    .put("positionDp", top()?.let { it / density }).put("openDp", openTop / density)
                                    .put("attached", coordinates?.isAttached).put("stillFrames", stillFrames)
                                    .put("destination", navigation.current?.destination?.name))
                                error("No observed frame for $stage; position=${top()}")
                            }
                        }
                        suspend fun follow(stage: String, done: () -> Boolean, reachedEnd: (Float) -> Boolean = { true }) {
                            val view = windowView
                            val sheetHeight = requireNotNull(coordinates).size.height.toFloat()
                            // Continue from the last valid (position, frame time) pair observed
                            // before the reversal, so the first frame after it is checked too.
                            val start = (lastFrameTop ?: top())
                                ?: error("Sheet was not attached when $stage began")
                            var previous = start
                            var previousTime = lastFrameTime
                            if (previousTime == 0L) {
                                samplingGaps++
                                undersampledStages += stage
                            }
                            samples.put(JSONObject().put("event", "$stage-reverse")
                                .put("previousTimeNanos", previousTime)
                                .put("previousPx", start).put("previousDp", start / density)
                                .put("sheetHeightPx", sheetHeight).put("sheetHeightDp", sheetHeight / density)
                                .put("openPx", openTop).put("openDp", openTop / density).put("density", density)
                                .put("carriedVelocityPxPerSecond", lastFrameVelocity)
                                .put("destination", navigation.current?.destination?.name))
                            var firstFrame = true
                            var frames = 0
                            var endpointWaitNanos = 0L
                            val startedAt = System.nanoTime()
                            try {
                            withTimeout(8_000L * scale) {
                                while (!done()) {
                                    val carried = lastFrameVelocity
                                    val time = awaitFrame()
                                    val value = top()
                                    if (value == null) {
                                        flushFrames()
                                        samples.put(JSONObject().put("event", stage).put("frameTimeNanos", time)
                                            .put("detached", true).put("lastPx", previous).put("lastDp", previous / density)
                                            .put("sinceLastSampleNanos", if (previousTime == 0L) 0L else time - previousTime))
                                        // A close ends with the sheet detached; any other disappearance
                                        // is the sheet leaving before reaching its endpoint. clear()
                                        // already emptied the route, so that state proves nothing here;
                                        // the window and the reached endpoint are what is checked.
                                        check(done()) { "Sheet left the screen during $stage before its endpoint" }
                                        check(reachedEnd(previous)) { "Sheet left the screen during $stage at $previous" }
                                        return@withTimeout
                                    }
                                    frameEvents.add(stage); frameTimes.add(time); framePositions.add(value)
                                    frames++
                                    if (firstFrame) {
                                        firstFrame = false
                                        samples.put(JSONObject().put("event", "$stage-first-frame")
                                            .put("frameTimeNanos", time).put("positionPx", value)
                                            .put("positionDp", value / density).put("deltaPx", value - previous)
                                            .put("seconds", if (previousTime == 0L) 0f else (time - previousTime) / 1_000_000_000f)
                                            .put("windowStable", windowView === view)
                                            .put("destination", navigation.current?.destination?.name))
                                    }
                                    check(windowView === view) { "Reversal recreated the sheet window" }
                                    val seconds = if (previousTime == 0L) 0f else (time - previousTime) / 1_000_000_000f
                                    if (previousTime == 0L) {
                                        previousTime = time
                                    } else if (seconds > .034f) {
                                        if (value == previous && reachedEnd(value)) {
                                            // Waiting at the endpoint is not travel; it is recorded
                                            // apart from motion gaps.
                                            endpointWaitNanos += time - previousTime
                                        } else {
                                            // Sparse samples cannot bound a spring's peak velocity or tell
                                            // a jump from ordinary travel; list the stage separately.
                                            samplingGaps++
                                            undersampledStages += stage
                                        }
                                    } else if (seconds > 0f) {
                                        check(withinLimit(sheetHeight, seconds, carried, value - previous)) {
                                            "Interrupted sheet jumped: $previous -> $value in ${seconds}s (carried $carried px/s)"
                                        }
                                    }
                                    previous = value
                                    previousTime = time
                                }
                            }
                            } catch (error: kotlinx.coroutines.TimeoutCancellationException) {
                                samples.put(JSONObject().put("event", "timeout").put("stage", stage)
                                    .put("positionDp", top()?.let { it / density }).put("openDp", openTop / density)
                                    .put("attached", coordinates?.isAttached).put("stillFrames", stillFrames)
                                    .put("destination", navigation.current?.destination?.name))
                                throw error
                            } finally {
                                flushFrames()
                                samplingCost.put(JSONObject().put("stage", stage).put("frames", frames)
                                    .put("nanos", System.nanoTime() - startedAt)
                                    .put("endpointWaitNanos", endpointWaitNanos))
                            }
                        }
                        // Compile and lay out the fixture before measuring short normal-speed
                        // transitions. Cold startup timing is a separate performance scenario.
                        navigation.open(BrowserSheetNavigation.Destination.MENU)
                        until("settled-open") { top()?.let { it < screen.resources.displayMetrics.heightPixels * .9f } == true }
                        var stableFrames = 0
                        var lastTop = requireNotNull(top())
                        until("stable-open") {
                            val position = top() ?: return@until false
                            stableFrames = if (kotlin.math.abs(lastTop - position) < .5f) stableFrames + 1 else 0
                            lastTop = position
                            stableFrames >= 3
                        }
                        val open = requireNotNull(top()).also { openTop = it }
                        navigation.clear()
                        until("settled-closed") { top() == null }
                        repeat(3) { frame() }
                        repeat(3) {
                            navigation.open(BrowserSheetNavigation.Destination.MENU)
                            until("moving-in") { top()?.let {
                                it > open + 12 * density && it < open + 280 * density
                            } == true }
                            navigation.clear()
                            // A normal close carries the surface to the hidden anchor before its
                            // window leaves; an early disappearance leaves it visibly on screen.
                            follow("close", { top() == null }) { last -> closeEndpointReached(last) }
                            repeat(3) { frame() }
                            navigation.open(BrowserSheetNavigation.Destination.MENU)
                            until("fully-open") { top()?.let { it <= open + 1 } == true }
                            navigation.clear()
                            until("moving-out") { top()?.let { it > open + 12 * density } == true }
                            navigation.open(BrowserSheetNavigation.Destination.MENU)
                            follow("reopen", { top()?.let { it <= open + 1 } == true }, { last -> last <= open + 1 })
                            check(navigation.current?.destination == BrowserSheetNavigation.Destination.MENU)
                            navigation.back(requireNotNull(navigation.current))
                            until("settled-closed") { top() == null }
                            repeat(3) { frame() }
                            check(navigation.current == null)
                        }
                        completed.complete(Unit)
                    } catch (error: Throwable) {
                        completed.completeExceptionally(error)
                    }
                }
            } }
        }
        runBlocking { withTimeout(60_000L * animationScale.toInt()) { completed.await() } }
    }

    /**
     * A busy page keeps its own header disabled and cannot be dismissed from outside.
     *
     * Material 3 removes the scrim's close action entirely while dismissal is off, so the only
     * close affordance left is the page's own, and it has to report itself as disabled.
     */
    private fun checkBusyControls(screen: MainActivity) {
        var dismissals = 0
        runner.runOnMainSync {
            screen.setContent { PureBrowserTheme {
                BrowserBottomSheet(onDismissRequest = { dismissals++ }, dismissEnabled = false) {
                    Column(Modifier.fillMaxWidth().height(240.dp)) {
                        BrowserSheetHeader("Busy fixture", onBack = browserSheetDismiss())
                    }
                }
            } }
        }
        waitFor { nodes().any { it.text?.toString() == "Busy fixture" } }
        val backLabel = screen.getString(com.purebrowser.R.string.cd_back)
        runner.waitForIdleSync()
        val closeNodes = nodes().filter { it.contentDescription?.toString() == backLabel }
        check(closeNodes.size == 1) { "Missing busy header accessibility node" }
        closeNodes.forEach {
            // The description may be nested below the merged button and a Surface.
            val controls = generateSequence(it) { child -> child.parent }.take(4).toList()
            val disabled = controls.indexOfFirst { node -> !node.isEnabled }
            check(disabled >= 0) { "Busy ${it.contentDescription} has no disabled owner: $controls" }
            for (control in controls.take(disabled + 1)) {
                check(!control.isClickable)
                check(control.actionList.none { action -> action.id == AccessibilityNodeInfo.ACTION_CLICK })
            }
        }
        // A tap outside the sheet must reach nothing at all.
        val tap = SystemClock.uptimeMillis()
        val x = screen.resources.displayMetrics.widthPixels / 2f
        val y = screen.resources.displayMetrics.heightPixels / 4f
        MotionEvent.obtain(tap, tap, MotionEvent.ACTION_DOWN, x, y, 0).also { runner.sendPointerSync(it); it.recycle() }
        MotionEvent.obtain(tap, tap + 16, MotionEvent.ACTION_UP, x, y, 0).also { runner.sendPointerSync(it); it.recycle() }
        check(dismissals == 0) { "A busy sheet dismissed from outside" }
        check(nodes().any { it.text?.toString() == "Busy fixture" }) { "A busy sheet left the screen" }
        samples.put(JSONObject().put("event", "busy-close-semantics").put("disabledNodes", closeNodes.size))
    }

    fun run() {
        val result = Bundle()
        var activity: MainActivity? = null
        var status = -1
        val originalScale = shell("settings get global animator_duration_scale")
        try {
            require(animationScale in setOf("1", "4")) { "Use animation-scale 1 or 4" }
            shell("settings put global animator_duration_scale $animationScale")
            val screen = runner.startActivitySync(Intent(runner.targetContext, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            activity = screen
            checkDockEditor(screen)
            checkSheetReversals(screen)
            checkBusyControls(screen)
            val host = SnackbarHostState()
            runner.runOnMainSync {
                screen.setContent { PureBrowserTheme {
                    Box(Modifier.fillMaxSize()) {
                        SwipeDismissSnackbarHost(host, Modifier.align(Alignment.Center).padding(16.dp))
                    }
                } }
                screen.lifecycleScope.launch { host.showSnackbar(message, "Undo", duration = SnackbarDuration.Indefinite) }
            }
            waitFor { rect() != null }; Thread.sleep(650)
            val initial = requireNotNull(rect())
            val density = screen.resources.displayMetrics.density
            val x = initial.centerX().toFloat(); val y = initial.centerY().toFloat()
            var down = 0L
            fun touch(action: Int, at: Float) {
                val now = SystemClock.uptimeMillis()
                if (action == MotionEvent.ACTION_DOWN) down = now
                MotionEvent.obtain(down, now, action, at, y, 0).also {
                    runner.sendPointerSync(it); it.recycle()
                }
            }
            fun drag(distance: Float) {
                touch(MotionEvent.ACTION_DOWN, x)
                for (step in 1..6) { touch(MotionEvent.ACTION_MOVE, x + distance * step / 6); Thread.sleep(20) }
            }
            fun hasCurrent(): Boolean {
                var value = false
                runner.runOnMainSync { value = host.currentSnackbarData != null }
                return value
            }
            drag(55 * density)
            val held = requireNotNull(rect()).left
            check(held > initial.left + 15 * density) { "Drag did not move the bar: $held vs ${initial.left}" }
            touch(MotionEvent.ACTION_UP, x + 55 * density)
            val released = requireNotNull(rect()).left
            check(released > initial.left + 3 * density) { "Release snapped to center: $released vs ${initial.left}" }
            waitFor { rect()?.left?.let { kotlin.math.abs(it - initial.left) < 3 } == true }
            check(hasCurrent())
            drag(120 * density)
            touch(MotionEvent.ACTION_CANCEL, x + 120 * density)
            waitFor { rect()?.left?.let { kotlin.math.abs(it - initial.left) < 3 } == true }
            check(hasCurrent()) { "Cancellation dismissed an action snackbar" }
            drag(120 * density)
            val dismissedFrom = requireNotNull(rect()).left
            touch(MotionEvent.ACTION_UP, x + 120 * density)
            val afterRelease = rect()
            if (afterRelease == null) {
                // Disappearance alone cannot prove that the release stayed continuous. Keep this
                // distinct from a sampled jump and make the missing frame fail the validation.
                samplingGaps++
                undersampledStages += "snackbar-dismissal"
                samples.put(JSONObject().put("event", "snackbar-dismissal").put("state", "undersampled"))
                error("No snackbar frame sampled after release; dismissal continuity is undersampled")
            }
            val continuous = afterRelease.left >= dismissedFrom - 3
            samples.put(JSONObject().put("event", "snackbar-dismissal")
                .put("state", if (continuous) "continuous" else "jump")
                .put("beforeReleasePx", dismissedFrom).put("afterReleasePx", afterRelease.left))
            check(continuous) { "Dismiss jumped back before fading" }
            waitFor { rect() == null }
            check(!hasCurrent())
            result.putString("checks", "Dock editor reverses mid-travel and settles without negative padding; sheet entrance/exit reversed on observed moving frames without recreating the window; a busy page keeps its own close control disabled and cannot be dismissed from outside; snackbar short drag returns continuously; cancellation preserves the action; dismissal retains release position")
        } catch (error: Throwable) {
            val folder = File(runner.targetContext.filesDir, "motion-validation").apply { mkdirs() }
            runner.uiAutomation.takeScreenshot()?.let { bitmap -> File(folder, "failure.png").outputStream().use {
                bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }; bitmap.recycle() }
            result.putString("failure", error.stackTraceToString()); status = 0
        } finally {
            val report = File(runner.targetContext.filesDir, "motion-validation/report-$animationScale.json")
            report.parentFile?.mkdirs()
            report.writeText(JSONObject().put("animationScale", animationScale).put("passed", status == -1)
                .put("samplingGaps", samplingGaps).put("undersampledStages", JSONArray(undersampledStages.toList()))
                .put("fullySampled", status == -1 && samplingGaps == 0)
                .put("failure", result.getString("failure")).put("samplingCost", samplingCost)
                .put("samples", samples).toString(2))
            result.putString("reportPath", report.path)
            shell(if (originalScale == "null") "settings delete global animator_duration_scale" else "settings put global animator_duration_scale $originalScale")
            activity?.let { screen -> runner.runOnMainSync { screen.finish() } }
        }
        runner.finish(status, result)
    }
}
