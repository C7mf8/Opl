package com.raed.videotoaudio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import java.io.File
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

class ConvertService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastNotif = 0L
    private val nm by lazy { getSystemService(NotificationManager::class.java) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            Store.cancelRequested = true
            Store.changed()
            if (!Store.running) stopSelf()
            return START_NOT_STICKY
        }
        createChannel()
        val type = if (Build.VERSION.SDK_INT >= 35) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
                   else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        ServiceCompat.startForeground(this, NOTIF_ID, progressNotification(), type)
        if (!Store.running) {
            Store.running = true
            Store.cancelRequested = false
            Store.changed()
            thread(name = "convert-main") { runQueue() }
        }
        return START_NOT_STICKY
    }

    private fun runQueue() {
        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "VideoToAudio:convert").apply { acquire(6 * 60 * 60 * 1000L) }
        val opts = Settings.load(this)
        val workers = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 3)
        val latch = CountDownLatch(workers)
        repeat(workers) { w ->
            thread(name = "convert-$w") {
                try {
                    while (!Store.cancelRequested) {
                        val item = Store.nextPending() ?: break
                        Store.changed()
                        convertOne(item, opts)
                        Store.changed()
                        updateNotification(false)
                    }
                } finally { latch.countDown() }
            }
        }
        latch.await()
        val wasCancelled = Store.cancelRequested
        Store.running = false
        Store.cancelRequested = false
        Store.changed()
        try { wakeLock?.release() } catch (_: Exception) {}
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        if (!wasCancelled) nm.notify(DONE_ID, doneNotification())
        stopSelf()
    }

    private fun convertOne(item: Item, opts: ConvertOptions) {
        val tmp = File(cacheDir, "conv_${item.id}.mp3")
        try {
            val title = Converter.baseName(item.name)
            val cover = if (opts.cover) Converter.extractCover(this, item.uri, opts.coverSecond, opts.squareCover) else null
            Converter.convertToFile(this, item.uri, tmp, title, opts, cover,
                progress = { p -> item.progress = p; Store.changed(); updateNotification(false) },
                isCancelled = { Store.cancelRequested })
            val fileName = "$title.mp3"
            item.outUri = Converter.saveToMediaStore(this, tmp, fileName, title, opts.overwrite)
            item.outName = fileName
            item.progress = 1f
            item.status = St.DONE
        } catch (e: CancelledException) {
            item.status = St.PENDING; item.progress = 0f
        } catch (e: Throwable) {
            item.status = St.ERROR
            item.error = friendly(e)
        } finally {
            tmp.delete()
        }
    }

    private fun friendly(e: Throwable): String = when (e) {
        is NoAudioException -> e.message!!
        is SecurityException -> "لا توجد صلاحية لقراءة الملف"
        is OutOfMemoryError -> "الذاكرة لا تكفي"
        is java.io.FileNotFoundException -> "الملف غير موجود أو حُذف"
        else -> e.message?.takeIf { it.any { c -> c in '؀'..'ۿ' } } ?: "تعذر تحويل هذا الملف"
    }

    @Synchronized
    private fun updateNotification(force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && now - lastNotif < 1000) return
        lastNotif = now
        if (Store.running) nm.notify(NOTIF_ID, progressNotification())
    }

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun progressNotification(): Notification {
        val c = Store.counts() // total, done, error, pending, converting
        val finished = c[1] + c[2]
        val active = c[1] + c[2] + c[3] + c[4]
        val cancel = PendingIntent.getService(this, 1, Intent(this, ConvertService::class.java).setAction(ACTION_CANCEL), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("جارٍ التحويل إلى MP3")
            .setContentText("$finished من $active")
            .setProgress(maxOf(active, 1), finished, active == 0)
            .setOngoing(true).setOnlyAlertOnce(true).setSilent(true)
            .setContentIntent(openApp())
            .addAction(0, "إيقاف", cancel)
            .build()
    }

    private fun doneNotification(): Notification {
        val c = Store.counts()
        val text = if (c[2] > 0) "تم تحويل ${c[1]} • فشل ${c[2]}" else "تم تحويل ${c[1]} ملف بنجاح"
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("اكتمل التحويل")
            .setContentText("$text — Music/${Converter.FOLDER}")
            .setAutoCancel(true).setContentIntent(openApp())
            .build()
    }

    private fun createChannel() {
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "التحويل", NotificationManager.IMPORTANCE_LOW))
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        Store.cancelRequested = true
    }

    companion object {
        const val CHANNEL = "convert"
        const val NOTIF_ID = 7
        const val DONE_ID = 8
        const val ACTION_CANCEL = "cancel"

        fun start(ctx: Context) {
            ctx.startForegroundService(Intent(ctx, ConvertService::class.java))
        }
        fun cancel(ctx: Context) {
            Store.cancelRequested = true
            Store.changed()
        }
    }
}
