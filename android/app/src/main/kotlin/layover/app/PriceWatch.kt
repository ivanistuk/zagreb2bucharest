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

/**
 * Checks the watched trips about once a day, also while the app is closed, and tells what's new. Android starts it every few
 * hours when there's internet, but can put that off or leave it out to save battery. So most of the times there's nothing to do.
 */
class PriceWatch : JobService() {
    private val scope = MainScope()

    override fun onStartJob(params: JobParameters): Boolean {
        val messages = Messages(this)
        if (!messages.allowed) return false
        val shared = Shared.of(this)
        scope.launch {
            shared.trips.watch(shared.store.load().wizzClub, Instant.now(), messages::send)
            jobFinished(params, false)
        }
        return true
    }

    /** Android needs it to end now. The trips that are left have their turn the next time. */
    override fun onStopJob(params: JobParameters): Boolean {
        scope.coroutineContext.cancelChildren()
        return false
    }

    override fun onDestroy() = scope.cancel()

    companion object {
        private const val JOB = 1
        private val EVERY = Duration.ofHours(4).toMillis()

        /** Starts the checks if any of the [trips] is watched, or ends them. They go on after the phone restarts. */
        fun schedule(context: Context, trips: List<SavedTrip>) {
            val jobs = context.getSystemService(JobScheduler::class.java)
            if (trips.none { it.watched }) return jobs.cancel(JOB)
            if (jobs.getPendingJob(JOB)?.intervalMillis == EVERY) return
            jobs.schedule(
                JobInfo.Builder(JOB, ComponentName(context, PriceWatch::class.java))
                    .setPeriodic(EVERY).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPersisted(true).build(),
            )
        }
    }
}

/** Notifications about saved trips. */
class Messages(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)

    /** Whether Android lets the app show them. */
    val allowed: Boolean
        get() = manager.areNotificationsEnabled() && manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE

    /** Tapping it opens the [trip]. A newer one about the same trip takes its place. */
    fun send(trip: SavedTrip, news: String) {
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Prices of saved trips", NotificationManager.IMPORTANCE_DEFAULT))
        val intent = Intent(context, MainActivity::class.java).putExtra(TRIP, trip.key).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val hour = LocalTime.now().hour
        manager.notify(
            trip.key, 1,
            NotificationCompat.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_flight).setAutoCancel(true)
                .setContentTitle(news).setContentText(trip.about()) // several of them are cut short, so the news comes first
                .setContentIntent(PendingIntent.getActivity(context, trip.key.hashCode(), intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
                .setSilent(hour !in DAYTIME).build(),
        )
    }

    /** Once the prices are on screen, the messages have done their job. */
    fun clear() = manager.cancelAll()

    companion object {
        /** The key of the trip to open. */
        const val TRIP = "layover.app.TRIP"
        private const val CHANNEL = "prices"

        /** The hours when a message may make a sound. */
        private val DAYTIME = 8..21
    }
}
