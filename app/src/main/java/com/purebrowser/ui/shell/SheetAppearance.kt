package com.purebrowser.ui.shell

import android.os.Build
import android.view.Window
import android.view.WindowManager.LayoutParams
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

/**
 * A sheet has its own window; its system bars must follow the app's chosen theme.
 *
 * Material 3 configures its dialog window while the sheet composes, so the app's preference is
 * applied now and again after that update instead of following the OS theme. The window stays
 * transparent: the sheet draws its own scrim and surface, and a painted bar would hide the page
 * behind a sheet that does not reach it.
 */
@Composable
internal fun ApplySheetSystemBars(window: Window) {
    val view = LocalView.current
    val light = MaterialTheme.colorScheme.surface.luminance() > 0.5f
    DisposableEffect(window, view, light) {
        val controller = WindowCompat.getInsetsController(window, view)
        val oldStatus = controller.isAppearanceLightStatusBars
        val oldNavigation = controller.isAppearanceLightNavigationBars
        val apply = Runnable {
            // Dialog initialization can reset the constructor's edge-to-edge flags.
            // Apply them after attachment; the sheet supplies its own safe insets.
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= 30)
                    LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS else LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            WindowCompat.setDecorFitsSystemWindows(window, false)
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
            controller.isAppearanceLightStatusBars = light
            controller.isAppearanceLightNavigationBars = light
        }
        // Applied now as well as posted: everything here is idempotent, and a window laid out for
        // even one frame with the theme's insets fitting is a frame the sheet can visibly jump in.
        // The posted pass stays because the library configures the window after composition and
        // the app's preference has to be the one that wins.
        apply.run()
        view.post(apply)
        onDispose {
            view.removeCallbacks(apply)
            controller.isAppearanceLightStatusBars = oldStatus
            controller.isAppearanceLightNavigationBars = oldNavigation
        }
    }
}
