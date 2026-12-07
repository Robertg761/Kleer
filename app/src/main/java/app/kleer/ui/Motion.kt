package app.kleer.ui

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics

/**
 * Three kinds of motion: orientation (pane changes, 240-360 ms, decelerate in / accelerate out, exits faster
 * than entrances), feedback (focus and press, springs so reversal keeps velocity) and ambience (billboard,
 * shimmer; slow, interruptible, first to go under reduced motion). No call site writes a literal tween.
 */
object Motion {
    const val Micro = 90
    const val Short = 160
    const val Medium = 240
    const val Long = 360
    const val XLong = 480
    const val Billboard = 900
    const val KenBurns = 16_000
    const val StaggerStep = 40
    const val StaggerMax = 8

    val Standard: Easing = CubicBezierEasing(0.2f, 0f, 0f, 1f)
    val Decelerate: Easing = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f)
    val Accelerate: Easing = CubicBezierEasing(0.3f, 0f, 0.8f, 0.15f)
    val Linear: Easing = LinearEasing

    val FocusIn: FiniteAnimationSpec<Float> = spring(dampingRatio = 0.78f, stiffness = 520f, visibilityThreshold = 0.0005f)
    val FocusOut: FiniteAnimationSpec<Float> = spring(dampingRatio = 1f, stiffness = 380f, visibilityThreshold = 0.0005f)
    val Press: FiniteAnimationSpec<Float> = spring(dampingRatio = 0.9f, stiffness = 900f, visibilityThreshold = 0.0005f)
    val Settle: FiniteAnimationSpec<Float> = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow)
}

/** Resolved once per window. [reduced] means the user (or developer options) disabled animation. */
@Immutable class MotionSpec(val reduced: Boolean) {
    fun <T> tween(ms: Int, delay: Int = 0, easing: Easing = Motion.Standard): FiniteAnimationSpec<T> =
        if (reduced) androidx.compose.animation.core.tween(minOf(ms, 100), 0, LinearEasing)
        else androidx.compose.animation.core.tween(ms, delay, easing)
    fun <T> spring(spec: FiniteAnimationSpec<T>): FiniteAnimationSpec<T> = if (reduced) snap() else spec
}

val LocalMotion = staticCompositionLocalOf { MotionSpec(false) }

/**
 * Compose already scales durations by ANIMATOR_DURATION_SCALE; with scale 0 spatial moves become snaps and loops
 * freeze. Observing it lets decorative motion (shimmer, Ken Burns, billboard rotation) be removed instead.
 */
@Composable fun rememberMotionSpec(): MotionSpec {
    val context = LocalContext.current
    var reduced by remember { mutableStateOf(readReducedMotion(context)) }
    DisposableEffect(context) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { reduced = readReducedMotion(context) }
        }
        val resolver = context.contentResolver
        resolver.registerContentObserver(Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, observer)
        onDispose { resolver.unregisterContentObserver(observer) }
    }
    return remember(reduced) { MotionSpec(reduced) }
}

private fun readReducedMotion(context: Context): Boolean =
    Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f

/** True once an AnimatedContent/AnimatedVisibility child has begun leaving. */
@Composable fun AnimatedVisibilityScope.isExiting(): Boolean = transition.targetState == EnterExitState.PostExit

/** Exiting content must not be reachable by focus, pointer or accessibility while it fades out. */
fun Modifier.inert(inert: Boolean): Modifier = if (!inert) this else this
    .then(InertMark)
    .focusProperties { canFocus = false }
    .clearAndSetSemantics { }
    .pointerInput(Unit) {
        awaitPointerEventScope { while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() } }
    }

/** Keep the last non-null value so an exit animation can still draw after its state becomes null. */
@Composable fun <T : Any> rememberHeld(value: T?): T? {
    val held = remember { arrayOfNulls<Any>(1) }
    if (value != null) held[0] = value
    @Suppress("UNCHECKED_CAST") return value ?: held[0] as T?
}

/**
 * Marks inert content for a control inside it that wants to know. A page's focus memory asks before it sends the
 * remote back to a remembered control: one that is fading out cannot take focus, and a request sent there is lost.
 */
internal object InertKey
private object InertMark : androidx.compose.ui.node.ModifierNodeElement<InertMarkNode>() {
    override fun create() = InertMarkNode()
    override fun update(node: InertMarkNode) {}
    override fun hashCode() = 7919
    override fun equals(other: Any?) = other === this
}
private class InertMarkNode : Modifier.Node(), androidx.compose.ui.node.TraversableNode {
    override val traverseKey: Any = InertKey
}
