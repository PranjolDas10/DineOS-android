package dev.dineos.app.ui.theme

import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp

/** The app's one motion: content settles into place, rising 8dp while it fades in over 480ms on
 * the website's ease-out curve, so the phone moves like the cover that sells it. */
object Motion {
    val settleDistance = 8.dp
    const val SETTLE_MILLIS = 480
    val easeOut = CubicBezierEasing(0.22f, 1f, 0.36f, 1f)
}

/** True when the owner switched animations off (Settings > Accessibility > Remove animations,
 * which sets the animator duration scale to 0). Android has no separate "reduce motion" switch.
 * Watched, not read once: flipping the switch with the app open takes effect on the next screen. */
@Composable
fun reducedMotion(): Boolean {
    val resolver = LocalContext.current.contentResolver
    fun read() = Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    var off by remember(resolver) { mutableStateOf(read()) }
    DisposableEffect(resolver) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { off = read() }
        }
        resolver.registerContentObserver(Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, observer)
        onDispose { resolver.unregisterContentObserver(observer) }
    }
    return off
}

/** A screen arriving: the settle, or an instant cut under reduced motion. */
@Composable
fun settleIn(): EnterTransition {
    if (reducedMotion()) return EnterTransition.None
    val rise = with(LocalDensity.current) { Motion.settleDistance.roundToPx() }
    return fadeIn(tween(Motion.SETTLE_MILLIS, easing = Motion.easeOut)) +
        slideInVertically(tween(Motion.SETTLE_MILLIS, easing = Motion.easeOut)) { rise }
}

/** A screen leaving gets out of the way fast, so two screens are never both readable. */
@Composable
fun settleOut(): ExitTransition =
    if (reducedMotion()) ExitTransition.None else fadeOut(tween(Motion.SETTLE_MILLIS / 4, easing = Motion.easeOut))
