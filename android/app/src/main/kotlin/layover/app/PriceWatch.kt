package layover.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import java.time.Duration
import java.time.Instant
import java.time.LocalTime
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import layover.week

/**
 * Checks the watched trips and searches about once a day, also while the app is closed, and tells what's new. Android starts it
 * every few hours when there's internet, but can put that off or leave it out to save battery. So most of the times there's nothing to do.
 */
class PriceWatch : JobService() {
    private val scope = MainScope()

    override fun onStartJob(params: JobParameters): Boolean {
        val shared = Shared.of(this)
        shared.checkStarted()
        val messages = Messages(this)
        if (!messages.allowed) return false
        scope.launch {
            val settings = shared.store.load()
            shared.trips.watch(settings.wizzClub, Instant.now(), messages::send)
            shared.whileAway { shared.searches.check(settings, Instant.now(), messages::send) }
            jobFinished(params, false)
        }
        return true
    }

    /** Android needs it to end now. What is left has its turn the next time. */
    override fun onStopJob(params: JobParameters): Boolean {
        scope.coroutineContext.cancelChildren()
        return false
    }

    override fun onDestroy() = scope.cancel()

    companion object {
        private const val JOB = 1
        private val EVERY = Duration.ofHours(4).toMillis()

        /** Starts the checks if there's anything to [watch], or ends them. They go on after the phone restarts. */
        fun schedule(context: Context, watch: Boolean) {
            val jobs = context.getSystemService(JobScheduler::class.java)
            if (!watch) return jobs.cancel(JOB)
            if (jobs.getPendingJob(JOB)?.intervalMillis == EVERY) return
            jobs.schedule(
                JobInfo.Builder(JOB, ComponentName(context, PriceWatch::class.java))
                    .setPeriodic(EVERY).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPersisted(true).build(),
            )
        }
    }
}

/** Notifications about saved trips and searches. */
class Messages(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)

    /** Whether Android lets the app show them. */
    val allowed: Boolean
        get() = manager.areNotificationsEnabled() && manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE

    /** Tapping it opens the [trip]. A newer one about the same trip takes its place. */
    fun send(trip: SavedTrip, news: List<String>) = send(ABOUT_TRIP, trip.key, news.first(), (news.drop(1) + trip.about()).joinToString("\n")) { putExtra(TRIP, trip.key) }

    /**
     * Tapping it opens the [search], at the weekend or week if it's only about one. All of them are in the same message,
     * because Android puts several into a group, and that only opens the app.
     */
    fun send(search: SeenSearch, news: List<Cheaper>) = send(ABOUT_SEARCH, search.form.tag, news.first().text, (news.drop(1).map { it.text } + search.form.about()).joinToString("\n")) {
        putExtra(SEARCH, Json.encodeToString(search.form))
        news.singleOrNull()?.let { putExtra(WEEK, it.period.start.week.toString()) }
    }

    private fun send(about: Int, tag: String, title: String, text: String, extras: Intent.() -> Unit) {
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Price changes", NotificationManager.IMPORTANCE_DEFAULT))
        val intent = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP).apply(extras)
        val hour = LocalTime.now().hour
        manager.notify(
            tag, about,
            NotificationCompat.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_flight).setAutoCancel(true)
                .setContentTitle(title).setContentText(text) // several of them are cut short, so the news comes first
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(PendingIntent.getActivity(context, tag.hashCode(), intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
                .setSilent(hour !in DAYTIME).build(),
        )
    }

    /** Once the prices of the saved trips are on screen, the messages about them have done their job. */
    fun clearTrips() = manager.activeNotifications.filter { it.id == ABOUT_TRIP }.forEach { manager.cancel(it.tag, it.id) }

    /** The same for those of a [search]. */
    fun clear(search: Form) = manager.cancel(search.tag, ABOUT_SEARCH)

    /** Tells searches apart, also when some of the days are over by the next message. */
    private val Form.tag: String get() = "${copy(start = end).hashCode()}"

    companion object {
        /** The key of the trip to open. */
        const val TRIP = "layover.app.TRIP"

        /** The search to open, and the Monday of the weekend or week if it's about a single one. */
        const val SEARCH = "layover.app.SEARCH"
        const val WEEK = "layover.app.WEEK"
        private const val ABOUT_TRIP = 1
        private const val ABOUT_SEARCH = 2
        private const val CHANNEL = "prices"

        /** The hours when a message may make a sound. */
        private val DAYTIME = 8..21
    }
}
