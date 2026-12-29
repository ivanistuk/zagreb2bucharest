@file:UseSerializers(InstantText::class)

package layover.app

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import java.time.Duration
import java.time.Instant
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers
import layover.InstantText

/**
 * Finds out whether the phone lets [PriceWatch] run while the app is closed. Some hold it back until you open the app, to save battery.
 * [left] is when the app was closed, or null while it's on screen, and [runs] are the last times that the check was started since then.
 */
@Serializable
data class Rounds(
    val left: Instant? = null,
    val runs: List<Instant> = emptyList(),
    /** Whether the checks were held back the last time that this could be told. */
    val held: Boolean = false,
    /** Whether that was in spite of being exempt from battery saving. */
    val exempt: Boolean = false,
) {
    fun closed(now: Instant) = copy(left = now, runs = emptyList())

    fun ran(now: Instant) = if (left == null) this else copy(runs = (runs + now).takeLast(KEPT))

    /** The app is opened. The phone has been on since [on]. Only if there was something to check, or [watching], a check can be missing. */
    fun opened(now: Instant, on: Instant, watching: Boolean, exempt: Boolean): Rounds {
        val since = maxOf(left ?: return this, on)
        // Opening the app lets a check start that was held back.
        val last = runs.filter { it < now - AT_ONCE }.maxOrNull()?.takeIf { it > since }
        val seen = copy(left = null, runs = emptyList())
        return when {
            watching && Duration.between(last ?: since, now) >= OVERDUE -> seen.copy(held = true, exempt = exempt)
            last != null && last > since + SOON -> seen.copy(held = false)
            else -> seen // it wasn't closed long enough to tell
        }
    }
}

/** Android should start it every four hours, and at least every eight. A phone that nobody touches can take a bit longer. */
private val OVERDUE = Duration.ofHours(12)
private val AT_ONCE = Duration.ofMinutes(1)

/** Before that, the phone may not have begun to hold it back. */
private val SOON = Duration.ofHours(1)
private const val KEPT = 5

/** What to say if the phone holds the checks back, and the [button] that helps. It has a [short] name where there's little space. */
class HeldBack(val text: String, val button: String, val short: String, val help: () -> Unit)

/** Null as long as there's no sign that the phone holds the checks back, or right after you've allowed them. */
@Composable
fun heldBack(): HeldBack? {
    val context = LocalContext.current
    val rounds = Shared.of(context).rounds
    var exempt by remember { mutableStateOf(context.isExempt) }
    LifecycleResumeEffect(context) {
        exempt = context.isExempt
        onPauseOrDispose {}
    }
    return when {
        !rounds.held -> null
        !exempt -> HeldBack("Your phone seems to hold the checks back until you open ZaBu, to save battery.", "Allow in the background", "Allow", context::askToRun)
        rounds.exempt -> HeldBack("Your phone still seems to hold the checks back. Its battery settings for ZaBu may have a switch for background activity.", "Open settings", "Settings", context::openAppSettings)
        else -> null
    }
}

/** Whether battery saving leaves the app alone. */
val Context.isExempt: Boolean get() = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)

/** Android asks whether the app may always run in the background. Google Play only lets some apps do that, but this one isn't there. */
@SuppressLint("BatteryLife")
private fun Context.askToRun() = try {
    startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, "package:$packageName".toUri()))
} catch (_: ActivityNotFoundException) {
    openAppSettings()
}

private fun Context.openAppSettings() = startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:$packageName".toUri()))
