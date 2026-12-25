package app.fmaps

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import app.fmaps.core.Journey
import app.fmaps.core.Place
import app.fmaps.core.Point
import app.fmaps.core.Stops
import app.fmaps.core.pack
import app.fmaps.core.unpackJourney
import java.time.LocalDate
import java.time.LocalDateTime

/** A journey that someone is going to make, in a form that other parts of Android can carry. */
class Outing(val journey: Journey, val day: LocalDate, val from: Place, val to: Place) {
    private val numbers = journey.pack()
    fun same(o: Outing?) = o != null && day == o.day && numbers.contentEquals(o.numbers)

    /** Whether it ended a while ago. The list of recent apps can bring back a trip from days before. */
    val over get() = Stops.secondOf(day, LocalDateTime.now(ISTANBUL)) > journey.end + 3600

    fun toBundle() = Bundle().apply {
        putIntArray(JOURNEY, numbers)
        putString(DAY, day.toString())
        putBundle(FROM, pack(from))
        putBundle(TO, pack(to))
    }

    /** Opens the app with the steps of this journey. */
    fun openApp(context: Context): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).setAction(OPEN).putExtras(toBundle())
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    companion object {
        const val OPEN = "app.fmaps.OPEN"
        private const val JOURNEY = "journey"
        private const val DAY = "day"
        private const val FROM = "from"
        private const val TO = "to"

        /** Null if a bundle holds no journey, or one that is not whole. */
        fun of(b: Bundle?): Outing? = runCatching {
            Outing(unpackJourney(b!!.getIntArray(JOURNEY)!!), LocalDate.parse(b.getString(DAY)), unpack(b.getBundle(FROM)!!), unpack(b.getBundle(TO)!!))
        }.getOrNull()

        fun pack(p: Place) = Bundle().apply {
            putString("name", p.name)
            putDouble("lat", p.point.lat)
            putDouble("lon", p.point.lon)
            putBoolean("mine", p.mine)
        }

        fun unpack(b: Bundle) = Place(b.getString("name", ""), Point(b.getDouble("lat"), b.getDouble("lon")), b.getBoolean("mine"))
    }
}

/** The two kinds of notifications: a quiet one that stays, and those that make themselves heard. */
object Notices {
    const val QUIET = "following"
    const val LOUD = "alerts"
    const val ONGOING = 1
    const val ALERT = 2

    fun prepare(context: Context) {
        val quiet = NotificationChannel(QUIET, context.getString(R.string.channel_quiet), NotificationManager.IMPORTANCE_LOW)
        val loud = NotificationChannel(LOUD, context.getString(R.string.channel_loud), NotificationManager.IMPORTANCE_HIGH).apply {
            enableVibration(true)
            vibrationPattern = longArrayOf(0, 400, 200, 400, 200, 600) // long enough to be felt in a pocket
        }
        context.getSystemService(NotificationManager::class.java).createNotificationChannels(listOf(quiet, loud))
    }

    fun build(context: Context, channel: String, title: String, text: String): Notification.Builder =
        Notification.Builder(context, channel).setSmallIcon(R.drawable.bus).setColor(context.getColor(R.color.pin))
            .setContentTitle(title).setContentText(text).setStyle(Notification.BigTextStyle().bigText(text))
            .setCategory(Notification.CATEGORY_NAVIGATION)

    fun alert(context: Context, outing: Outing, title: String, text: String) {
        val notice = build(context, LOUD, title, text).setContentIntent(outing.openApp(context)).setAutoCancel(true).setTimeoutAfter(10 * 60_000L)
        context.getSystemService(NotificationManager::class.java).notify(ALERT, notice.build())
    }
}

/** Reminds of one later journey, ten minutes before it is time to leave. A new reminder takes the place of the old one. */
object Reminder {
    const val AHEAD = 600

    private fun memory(context: Context) = context.getSharedPreferences("reminder", Context.MODE_PRIVATE)

    private fun key(o: Outing) = o.day.toString() + " " + o.journey.pack().joinToString(",")

    fun isSet(context: Context, outing: Outing) = memory(context).getString("for", "") == key(outing)

    private fun intent(context: Context, extras: Bundle?) = PendingIntent.getBroadcast(
        context, 0, Intent(context, ReminderReceiver::class.java).apply { extras?.let(::putExtras) },
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    fun set(context: Context, outing: Outing) {
        val at = (outing.day.atStartOfDay(ISTANBUL).toEpochSecond() + outing.journey.start - AHEAD) * 1000
        val alarms = context.getSystemService(AlarmManager::class.java)
        val intent = intent(context, outing.toBundle())
        // Android 12 lets people forbid exact alarms. Then it may come some minutes late.
        if (alarms.canScheduleExactAlarms()) alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent)
        else alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent)
        memory(context).edit().putString("for", key(outing)).apply()
    }

    fun cancel(context: Context) {
        context.getSystemService(AlarmManager::class.java).cancel(intent(context, null))
        forget(context)
    }

    fun forget(context: Context) = memory(context).edit().clear().apply()
}

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val outing = Outing.of(intent.extras) ?: return
        Reminder.forget(context)
        Notices.prepare(context)
        val start = outing.journey.start
        val time = "%02d:%02d".format(start / 3600 % 24, start / 60 % 60)
        Notices.alert(context, outing, context.getString(R.string.reminder_title, time), context.getString(R.string.reminder_text, outing.to.name))
    }
}
