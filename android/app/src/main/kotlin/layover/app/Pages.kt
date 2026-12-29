package layover.app

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput

/** Whether this is the page that you see or are on the way to, and not one that is just going away. */
val LocalIsCurrent = compositionLocalOf { true }

private const val MOVE = 250

/**
 * Shows the [page]. A [deeper] one comes in from the side over the last one, and going back takes it away again. Without
 * animations in the phone's settings, that happens at once. A page on its way out still needs what it shows, see [latest].
 */
@Composable
fun <P> Pages(page: P, deeper: (P) -> Int, content: @Composable (P) -> Unit) {
    AnimatedContent(
        page, Modifier.fillMaxSize(),
        transitionSpec = {
            val depth = deeper(targetState)
            if (depth >= deeper(initialState)) ContentTransform(fadeIn(tween(MOVE)) + slideInHorizontally(tween(MOVE)) { it / 8 }, ExitTransition.KeepUntilTransitionsFinished, depth.toFloat(), null)
            else ContentTransform(EnterTransition.None, fadeOut(tween(MOVE)) + slideOutHorizontally(tween(MOVE)) { it / 8 }, depth.toFloat(), null)
        },
        label = "page",
    ) { shown ->
        val current = LocalIsCurrent.current && transition.targetState == EnterExitState.Visible
        CompositionLocalProvider(LocalIsCurrent provides current) {
            Box(if (current) Modifier else Modifier.ignoringTouches()) { content(shown) }
        }
    }
}

/** So that a second tap on "Back" doesn't go back twice, and no button is pressed while it fades away. */
private fun Modifier.ignoringTouches() = pointerInput(Unit) {
    awaitPointerEventScope { while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() } }
}

/** The [value], or the last one there was. */
@Composable
fun <T : Any> latest(value: T?): T? {
    val last = remember { arrayOfNulls<Any>(1) }
    if (value != null) last[0] = value
    @Suppress("UNCHECKED_CAST")
    return last[0] as T?
}
