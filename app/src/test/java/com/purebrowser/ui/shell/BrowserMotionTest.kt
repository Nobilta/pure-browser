package com.purebrowser.ui.shell

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.TweenSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The shape of each movement, not its speed.
 *
 * Speed is easy to eyeball and easy to change by taste, which is how a motion system drifts. Shape
 * is what a user actually feels as "arriving" or "heaving itself in", and it is measurable, so these
 * tests hold it down: a surface the user opened has to be most of the way there almost immediately
 * and then brake, while motion a finger drives has to be able to continue from a speed rather than
 * replay a curve.
 *
 * The numbers are Material 3's own curve, evaluated at the same points, so a spec that stops being
 * the spec's curve fails here instead of on someone's phone. The sheet's own entrance, exit and
 * drag settle are not here: Material 3's `ModalBottomSheet` owns them, and its motion specs are
 * internal to the component.
 */
class BrowserMotionTest {

    private fun sample(spec: FiniteAnimationSpec<Float>, at: Float): Float {
        val tween = spec as? TweenSpec<Float> ?: error("not a curve: $spec")
        val easing: Easing = tween.easing ?: error("a curve is expected to name its easing")
        return easing.transform(at)
    }

    /** Material 3 `easing.emphasised`, which is also `easing.standard`. */
    private val md3Emphasized = CubicBezierEasing(.2f, 0f, 0f, 1f)

    /** Material 3 `easing.standard decelerate`. */
    private val md3StandardDecelerate = CubicBezierEasing(0f, 0f, 0f, 1f)

    /** Material 3 `easing.standard accelerate`. */
    private val md3StandardAccelerate = CubicBezierEasing(.3f, 0f, 1f, 1f)

    @Test
    fun theCurvesAreMaterial3sOwn() {
        // Sampled from the spec's published curve; a hand-tuned replacement would drift off it.
        for (point in listOf(.1f, .25f, .5f, .75f)) {
            assertEquals(
                "a page arriving uses easing.standard decelerate",
                md3StandardDecelerate.transform(point), sample(BrowserMotion.pageArrive<Float>(), point), 1e-4f,
            )
            assertEquals(
                "a surface beginning and ending on screen uses easing.emphasized",
                md3Emphasized.transform(point), sample(BrowserMotion.contentCross<Float>(), point), 1e-4f,
            )
            assertEquals(
                "a small surface leaving uses easing.standard accelerate",
                md3StandardAccelerate.transform(point), sample(BrowserMotion.localDepart<Float>(), point), 1e-4f,
            )
        }
    }

    @Test
    fun anArrivingPageIsWellInBeforeItsTravelEnds() {
        // A page pushed inside the sheet enters on the decelerate curve, so it has to be readable
        // while it is still moving rather than fading in over the whole of its travel.
        val spec = BrowserMotion.pageArrive<Float>()
        val atOneTenth = sample(spec, .1f)
        assertTrue("an arriving page arrives decisively: $atOneTenth", atOneTenth > .3f)
        assertTrue("and is well in by a third of the way: ${sample(spec, .33f)}", sample(spec, .33f) > .6f)
        var previous = 0f
        for (step in 1..20) {
            val value = sample(spec, step / 20f)
            assertTrue("arrival must not go backwards at $step/20", value >= previous)
            previous = value
        }
        assertEquals("and settles exactly", 1f, sample(spec, 1f), 1e-4f)
    }

    @Test
    fun everyExitIsShorterThanTheEntranceItMirrors() {
        // Material 3's rule, and the only thing that keeps a back-loaded exit from feeling slow.
        // The sheet's own pair is the component's; the only entrance and exit this app still owns
        // as a pair is the small surface a dialog or a floating bar travels on.
        val pairs = listOf(
            BrowserMotion.localArrive<Float>() to BrowserMotion.localDepart<Float>(),
        )
        for ((arrive, depart) in pairs) {
            val arriving = (arrive as TweenSpec<Float>).durationMillis
            val leaving = (depart as TweenSpec<Float>).durationMillis
            assertTrue("an exit must be shorter than its entrance: $leaving vs $arriving", leaving < arriving)
        }
    }

    @Test
    fun browserTransitionsUseTheNeutralDesignDurations() {
        // A curve is only half of a token; the duration is the other half.
        val durations = mapOf(
            BrowserMotion.pageArrive<Float>() to 180,
            BrowserMotion.pageReturn<Float>() to 140,
            BrowserMotion.localArrive<Float>() to 120,
            BrowserMotion.localDepart<Float>() to 100,
            BrowserMotion.contentCross<Float>() to 200,
            BrowserMotion.chromeFade<Float>() to 150,
            BrowserMotion.itemFadeIn<Float>() to 150,
            BrowserMotion.itemFadeOut<Float>() to 100,
        )
        for ((spec, expected) in durations) {
            assertEquals("unexpected duration for $spec", expected, (spec as TweenSpec<Float>).durationMillis)
        }
    }

    @Test
    fun motionAFingerDrivesCanContinueFromASpeed() {
        // The other half of the system: these are springs, because a tween started mid-flight
        // restarts its easing from zero and stops the surface dead.
        for (spec in listOf(BrowserMotion.chromeSpatial<Float>(), BrowserMotion.resume<Float>())) {
            val spring = spec as? SpringSpec<Float> ?: error("expected a spring: $spec")
            assertTrue("a spring carries velocity by construction: ${spring.dampingRatio}", spring.dampingRatio < 1f)
            assertTrue("and must actually be stiff enough to settle: ${spring.stiffness}", spring.stiffness >= 300f)
        }
    }

    @Test
    fun aResumeIsSlowerThanFollowingTheFinger() {
        // A resume carries a whole bar where the chrome carries a badge, so it must not be the
        // faster of the two.
        val following = BrowserMotion.chromeSpatial<Float>() as SpringSpec<Float>
        val resuming = BrowserMotion.resume<Float>() as SpringSpec<Float>
        assertTrue(
            "a settling bar must not outrun the chrome following a scroll",
            resuming.stiffness < following.stiffness,
        )
    }
}
