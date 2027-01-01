package app.steadyvideo

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.MutableStateFlow

sealed interface State {
    data object Start : State
    data class Ready(val film: Uri) : State
    data class Working(val film: Uri, val building: Boolean, val share: Float, val left: Int?) : State
    /** [tall]: higher than wide. [notes]: what else there is to say. */
    data class Done(val film: Uri, val steady: Uri, val tall: Boolean, val title: String, val notes: List<String>) : State
    data class Failed(val film: Uri?, val reason: String) : State
}

/** The one piece of work there can be at a time, and what the screen shows of it. */
object Work {
    val state = MutableStateFlow<State>(State.Start)
    @Volatile var stop = false
    @Volatile var seen = false                               // is the app on the screen?
    private var study: Study? = null
    private var studied: Uri? = null

    val busy get() = state.value is State.Working

    fun choose(film: Uri?) { if (!busy) state.value = if (film == null) State.Start else State.Ready(film) }

    fun start(context: Context, film: Uri, wish: Wish) {
        if (busy) return
        stop = false
        state.value = State.Working(film, false, 0f, null)
        val intent = Intent(context, WorkService::class.java).putExtra("wish", wish.text()).putExtra("film", film)
        // The service keeps the right to read the film, also when the screen is closed.
        val shared = Intent(intent).apply { clipData = ClipData.newRawUri("", film); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        try { context.startForegroundService(shared) } catch (e: SecurityException) { context.startForegroundService(intent) }
    }

    /** Runs on the service's thread. */
    fun run(context: Context, uri: Uri, wish: Wish, tell: (State.Working) -> Unit) {
        val began = SystemClock.elapsedRealtime()
        var target: Uri? = null
        val files = context.contentResolver
        try {
            val film = Film(context, uri)
            val room = StatFs(Environment.getExternalStorageDirectory().path).availableBytes
            val needed = max(film.bitrate, 4_000_000) / 8.0 * (film.micros / 1e6) * (if (wish.best) 2.2 else 1.3) + 50e6
            if (room < needed) throw Trouble("Your phone needs about ${(needed / 1e6).toInt()} MB of free space for this video.")

            val known = studied == uri && study != null
            val half = if (known) 0f else .45f
            var told = 0L
            fun step(building: Boolean, share: Float) {
                val now = SystemClock.elapsedRealtime()
                if (now - told < 250) return
                told = now
                val left = if (share > .06f && now - began > 4000) ((now - began) / share * (1 - share) / 1000).toInt() else null
                State.Working(uri, building, share, left).let { state.value = it; tell(it) }
            }
            if (!known) {
                study?.close(); study = null; studied = null
                study = study(film, { stop }) { step(false, it * half) }
                studied = uri
            }
            val study = study!!
            val plan = study.plan(wish)
            if (stop) throw Stopped()

            target = files.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, "${film.name}-steady.mp4")
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/Steady Video")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }) ?: throw Trouble("The gallery did not accept a new video.")
            val sounds = files.openFileDescriptor(target, "rw")!!.use { file ->
                build(film, study, wish, file.fileDescriptor, { stop }) { step(true, half + it * (1 - half)) }
            }
            files.update(target, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
            Log.i("Steady", "done in ${SystemClock.elapsedRealtime() - began} ms, crop ${plan.crop}, less ${plan.less}")
            state.value = State.Done(uri, target, (film.height > film.width) != (film.turned % 180 != 0), title(wish, plan), notes(wish, plan, sounds))
        } catch (e: Throwable) {
            target?.let { runCatching { files.delete(it, null, null) } }
            if (e is Stopped) state.value = State.Ready(uri)
            else {
                Log.e("Steady", "failed", e)
                state.value = State.Failed(uri, when (e) {
                    is Trouble -> e.message!!
                    is SecurityException, is java.io.FileNotFoundException -> "The app may no longer open this video. Choose it again."
                    is OutOfMemoryError -> "This video is too large for the memory of this phone."
                    else -> "This video could not be made steady (${e.javaClass.simpleName}: ${e.message})."
                })
            }
        }
    }

    private fun title(wish: Wish, plan: Plan) = when {
        wish.fix == Fix.Wobble -> if (plan.wobbled) "Wobble corrected" else "No wobble found"
        plan.less > 0 -> "${plan.less}% less shaking"
        else -> "This video was already steady"
    }

    private fun notes(wish: Wish, plan: Plan, sounds: Boolean) = buildList {
        val edge = kotlin.math.ceil(plan.crop * 50).toInt()
        add(if (wish.fill) "Nothing cut. Edges filled in where needed, up to $edge%" else "Cut $edge% off each edge")
        if (wish.fix != Fix.Wobble && plan.less in 1..79 && wish.cut < 11 && !wish.own) add("Still too much movement? Press Change and choose Strong.")
        if (!sounds) add("The sound of this video could not be copied.")
        if (plan.followed < .6) add("Parts are too dark or blurred to follow, so they may still shake.")
    }

    private fun max(a: Int, b: Int) = if (a > b) a else b
}

/** Keeps the work going when the user leaves the app or the screen goes dark. */
class WorkService : Service() {
    private val notes by lazy { getSystemService(NotificationManager::class.java) }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, id: Int): Int {
        notes.createNotificationChannel(NotificationChannel("work", "Progress", NotificationManager.IMPORTANCE_LOW))
        notes.createNotificationChannel(NotificationChannel("done", "Video is ready", NotificationManager.IMPORTANCE_DEFAULT))
        val kind = if (Build.VERSION.SDK_INT >= 35) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        startForeground(1, note("work", "Making your video steady", 0), kind)
        @Suppress("DEPRECATION") val film = intent?.getParcelableExtra<Uri>("film")
        if (film == null) { stopSelf(); return START_NOT_STICKY }
        val wish = Wish.of(intent.getStringExtra("wish"))
        thread(name = "work") {
            val awake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "steady:work").apply { acquire(6 * 3600_000L) }
            try {
                var told = -1
                Work.run(this, film, wish) { val percent = (it.share * 100).toInt(); if (percent != told) { told = percent; notes.notify(1, note("work", "Making your video steady", percent)) } }
            } finally { awake.release() }
            stopForeground(STOP_FOREGROUND_REMOVE)
            val text = when (Work.state.value) { is State.Done -> "Your steady video is ready"; is State.Failed -> "Your video could not be made steady"; else -> null }
            if (text != null && !Work.seen) notes.notify(2, note("done", text, null))
            stopSelf(id)
        }
        return START_NOT_STICKY
    }

    /** Android 15 and newer allow six hours a day of this kind of work. */
    override fun onTimeout(startId: Int, type: Int) { Work.stop = true; stopSelf() }

    private fun note(channel: String, text: String, percent: Int?): Notification = Notification.Builder(this, channel)
        .setSmallIcon(R.drawable.ic_mark).setContentTitle(text).setAutoCancel(percent == null).setOngoing(percent != null).setOnlyAlertOnce(true)
        .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
        .apply { if (percent != null) { setProgress(100, percent, percent == 0); setContentText("$percent%") } }
        .build()
}
