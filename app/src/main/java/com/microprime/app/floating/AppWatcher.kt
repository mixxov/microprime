package com.microprime.app.floating

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Отслеживает, какое приложение сейчас на переднем плане.
 *
 * Использует [UsageStatsManager] — это единственный штатный способ узнать
 * текущее foreground-приложение (нужно разрешение «Данные об использовании»).
 */
class AppWatcher(
    private val context: Context,
    private val onChanged: (String?) -> Unit
) {
    private val handler = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)

    @Volatile
    private var lastPackage: String? = null

    private val pollTask = object : Runnable {
        override fun run() {
            if (!running.get()) return
            val current = queryForegroundPackage()
            if (current != lastPackage) {
                lastPackage = current
                onChanged(current)
            }
            handler.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        handler.post(pollTask)
    }

    fun stop() {
        running.set(false)
        handler.removeCallbacks(pollTask)
    }

    /** Возвращает packageName текущего foreground-приложения. */
    private fun queryForegroundPackage(): String? {
        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
            ?: return null

        val now = System.currentTimeMillis()
        val begin = now - 10_000

        val events = try {
            usm.queryEvents(begin, now)
        } catch (t: Throwable) {
            return null
        }

        // Кто последний ушёл на передний план и ещё не ушёл в фон.
        val resumed = HashMap<String, Long>()
        val stopped = HashMap<String, Long>()

        val event = UsageEvents.Event()
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            when (event.eventType) {
                UsageEvents.Event.ACTIVITY_RESUMED,
                UsageEvents.Event.ACTIVITY_PAUSED,
                UsageEvents.Event.ACTIVITY_STOPPED -> {
                    val pkg = event.packageName ?: continue
                    val at = event.timeStamp
                    when (event.eventType) {
                        UsageEvents.Event.ACTIVITY_RESUMED -> resumed[pkg] = at
                        else -> stopped[pkg] = at
                    }
                }
            }
        }

        if (resumed.isEmpty()) return null

        // Из кандидатов (те, кто был на переднем плане) выбираем того,
        // у кого момент «ухода в фон» старше момента «выхода на передний план».
        var best: String? = null
        var bestAt = Long.MIN_VALUE
        for ((pkg, at) in resumed) {
            val gone = stopped[pkg] ?: continue
            if (gone > at && gone > bestAt) {
                bestAt = gone
                best = pkg
            }
        }

        // Если никто не ушёл в фон — берём самого последнего из RESUMED.
        if (best == null) {
            for ((pkg, at) in resumed) {
                if (at > bestAt) {
                    bestAt = at
                    best = pkg
                }
            }
        }

        return best
    }

    companion object {
        private const val POLL_INTERVAL_MS = 700L
    }
}
