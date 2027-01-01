package app.steadyvideo

import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.SurfaceTexture
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import android.view.TextureView
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.LifecycleStartEffect
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * One film, or two that play as one: the last is heard, the silent first is kept beside it. They play again and again.
 * Android's players are only touched on a thread of their own: when a phone's video decoder is slow, the screen goes on.
 */
private class Films(context: Context, private val films: List<Uri>, guess: Float, from: Int = 0) : AutoCloseable {
    var at by mutableIntStateOf(from); private set
    var length by mutableIntStateOf(0); private set
    var shape by mutableFloatStateOf(guess); private set      // width / height
    var playing by mutableStateOf(true); private set
    var failed by mutableStateOf(false); private set
    private val thread = HandlerThread("films").apply { start() }
    private val hand = Handler(thread.looper)
    private var players = emptyList<MediaPlayer>()
    private val surfaces = arrayOfNulls<Surface>(films.size)
    private val pace = FloatArray(films.size) { 1f }
    private var speed = 1f
    private var prepared = 0
    private var seeking = 0
    private var next = -1                                     // where to go after the seek that is under way
    private var held = false                                  // a finger is on the slider
    private var away = false                                  // the app is not in sight
    private var begun = false
    private var closed = false
    private var since = 0L
    private var late = 0                                      // how much later the silent film shows the same picture
    private val sound = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build()
    private val loudest = context.getSystemService(AudioManager::class.java)
    private val turn = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT).setAudioAttributes(sound)
        .setOnAudioFocusChangeListener({ if (it == AudioManager.AUDIOFOCUS_LOSS || it == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) on { if (playing) turnOff() } }, hand).build()

    init { on { if (films.size == 2) late = first(context, films[0]) - first(context, films[1]); players = films.map { MediaPlayer() }; players.forEachIndexed { i, p -> open(context.applicationContext, p, i) }; tick() } }

    private fun on(work: () -> Unit) = hand.post {
        if (!closed) try { work() } catch (e: Exception) { Log.w("Steady", "films", e); failed = true }
    }

    private fun open(context: Context, p: MediaPlayer, i: Int) {
        p.setAudioAttributes(sound)
        p.setOnErrorListener { _, what, extra -> Log.w("Steady", "films: player $i: $what $extra"); failed = true; true }
        p.setOnPreparedListener { on {
            prepared++
            if (i < films.size - 1) p.setVolume(0f, 0f) else if (p.videoHeight > 0) shape = p.videoWidth.toFloat() / p.videoHeight
            p.isLooping = films.size == 1
            begin()
        } }
        p.setOnSeekCompleteListener { on { arrived() } }
        p.setOnCompletionListener { on { if (playing && !held && !away) seek(0) } }
        p.setDataSource(context, films[i]); p.prepareAsync()
    }

    fun show(i: Int, texture: SurfaceTexture) = on { surfaces[i] = Surface(texture); players[i].setSurface(surfaces[i]); if (begun) seek(at) else begin() }
    fun hide(i: Int, texture: SurfaceTexture) {
        if (!hand.post { if (!closed) runCatching { players[i].setSurface(null) }; surfaces[i]?.release(); surfaces[i] = null; texture.release() }) texture.release()
    }

    private fun begin() {
        if (begun || failed || prepared < films.size || surfaces.any { it == null }) return
        begun = true; length = players.minOf { it.duration }; seek(if (at < length - 200) at else 0)
    }

    /** All stop, go there, and go on together. */
    private fun seek(ms: Int) {
        if (!begun || failed) return
        at = ms
        if (seeking > 0) { next = ms; return }
        seeking = films.size
        players.forEachIndexed { i, p -> if (p.isPlaying) p.pause(); p.seekTo((if (i < films.size - 1) maxOf(0, ms + late) else ms).toLong(), MediaPlayer.SEEK_CLOSEST) }
    }

    private fun arrived() {
        if (seeking == 0 || --seeking > 0) return
        val ms = next; next = -1
        if (ms >= 0) seek(ms) else run()
    }

    private fun run() {
        if (!playing || held || away || !begun || failed || seeking > 0) return
        since = SystemClock.elapsedRealtime()
        loudest.requestAudioFocus(turn)
        val loud = if (speed == 1f) 1f else 0f
        players.last().setVolume(loud, loud)
        for (p in players) p.start()
        for (i in films.indices) go(i, speed)
    }

    private fun go(i: Int, pace: Float) {
        if (this.pace[i] == pace) return
        this.pace[i] = pace
        try { players[i].playbackParams = PlaybackParams().setSpeed(pace).setPitch(1f).setAudioFallbackMode(PlaybackParams.AUDIO_FALLBACK_MODE_DEFAULT) }
        catch (e: Exception) { Log.w("Steady", "films: speed $pace", e) }
    }

    private fun turnOff() { playing = false; seek(players.last().currentPosition) }

    /** When they stop, all show the same moment. */
    fun toggle() { on { if (begun && !failed) { if (playing) turnOff() else { playing = true; run() } } } }
    fun drag(ms: Int) { at = ms; on { held = true; seek(ms) } }
    fun drop() { on { held = false; run() } }
    fun speed(new: Float) { on { speed = new; if (playing && begun) seek(players.last().currentPosition) } }
    fun sleep() { on { if (!away) { away = true; loudest.abandonAudioFocusRequest(turn); if (begun) seek(players.last().currentPosition) } } }
    fun wake() { on { if (away) { away = false; if (begun) seek(at) } } }

    /** When the first picture appears: not at 0 in every film. */
    private fun first(context: Context, film: Uri): Int {
        val source = MediaExtractor()
        return try {
            source.setDataSource(context, film, null)
            source.selectTrack((0 until source.trackCount).first { source.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("video/") })
            (source.sampleTime / 1000f).roundToInt().coerceIn(0, 2000)
        } catch (e: Exception) { Log.w("Steady", "films: first picture", e); 0 } finally { source.release() }
    }

    /** Five times a second: the silent one goes a little faster or slower until both are at the same moment again. */
    private fun tick() {
        hand.postDelayed({ if (!closed) on { tick() } }, 200)
        if (!playing || held || away || seeking > 0 || !begun || failed) return
        at = players.last().currentPosition.coerceIn(0, length)
        if (films.size < 2) return
        val ahead = players[0].currentPosition - players[1].currentPosition - late
        val far = abs(ahead)
        Log.d("Steady", "compare: at $at, ahead $ahead, speed $speed")
        if (far > 400 && SystemClock.elapsedRealtime() - since > 3000) return seek(at)
        val pull = when { far > 200 -> .4f; far > 60 -> .2f; far > 15 -> .06f; else -> 0f }   // in steps: not a new speed every time
        go(0, speed * if (ahead > 0) 1 - pull else 1 + pull)
    }

    override fun close() {
        hand.post { closed = true; loudest.abandonAudioFocusRequest(turn); players.forEach { it.release() }; for (i in surfaces.indices) { surfaces[i]?.release(); surfaces[i] = null } }
        thread.quitSafely()
    }
}

/** Plays a video again and again. Another film goes on at the same moment, to compare. A tap pauses. */
@Composable
fun Player(film: Uri, modifier: Modifier) {
    val context = LocalContext.current
    val last = remember { arrayOfNulls<Films>(1) }
    val one = remember(film) { Films(context, listOf(film), 16f / 9, last[0]?.at ?: 0).also { last[0] = it } }
    DisposableEffect(one) { onDispose { one.close() } }
    LifecycleStartEffect(one) { one.wake(); onStopOrDispose { one.sleep() } }
    BoxWithConstraints(modifier.fillMaxWidth().pointerInput(one) { detectTapGestures { one.toggle() } }, Alignment.Center) {
        val w = min(maxWidth, maxHeight * one.shape)
        key(one) { Picture(one, 0, "Video", Modifier.size(w, w / one.shape)) }
    }
}

private val SPEEDS = listOf(1f, .5f, .25f)

/** The whole screen: the film as it was on the left, the calm one on the right, at the same moment. */
@Composable
fun Compare(before: Uri, after: Uri, tall: Boolean, close: () -> Unit) {
    val activity = LocalActivity.current ?: return
    val twin = remember { Films(activity, listOf(before, after), if (tall) 9f / 16 else 16f / 9) }
    var split by remember { mutableStateOf(false) }
    var line by remember { mutableFloatStateOf(.5f) }
    var slow by remember { mutableIntStateOf(0) }
    BackHandler(onBack = close)
    DisposableEffect(Unit) {
        val window = activity.window
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        activity.requestedOrientation = if (tall) ActivityInfo.SCREEN_ORIENTATION_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        bars.hide(WindowInsetsCompat.Type.statusBars())          // without the buttons below Android would explain itself on top of the films
        onDispose {
            activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            bars.show(WindowInsetsCompat.Type.statusBars())
            twin.close()
        }
    }
    LifecycleStartEffect(twin) { twin.wake(); onStopOrDispose { twin.sleep() } }

    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 12.dp, vertical = 8.dp)) {
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().pointerInput(twin) { detectTapGestures { twin.toggle() } }) {
            val gap = 6.dp
            val w = min(if (split) maxWidth else (maxWidth - gap) / 2, maxHeight * twin.shape)
            val h = w / twin.shape
            val y = (maxHeight - h) / 2
            val left = if (split) (maxWidth - w) / 2 else (maxWidth - gap) / 2 - w
            val right = if (split) left else (maxWidth + gap) / 2
            Picture(twin, 1, "Video after", Modifier.offset(right, y).size(w, h))
            val until = if (split) line else 1f
            Picture(twin, 0, "Video before", Modifier.offset(left, y).size(w, h).clip(GenericShape { size, _ -> addRect(Rect(0f, 0f, size.width * until, size.height)) }))
            Tag("Before", Modifier.offset(left, y).width(w), Alignment.TopStart)
            Tag("After", Modifier.offset(right, y).width(w), Alignment.TopEnd)
            if (split) Box(Modifier.offset(left, y).size(w, h).pointerInput(Unit) { detectHorizontalDragGestures { change, _ -> line = (change.position.x / size.width).coerceIn(0f, 1f) } }) {
                Box(Modifier.offset(w * line - 1.dp).width(2.dp).fillMaxHeight().background(Paper))
                Box(Modifier.align(Alignment.CenterStart).offset(w * line - 20.dp).size(40.dp).clip(CircleShape).background(Paper).semantics { contentDescription = "Line between before and after" }, Alignment.Center) {
                    Text("‹ ›", color = Ink, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                }
            }
            if (twin.failed) Text(
                "Your phone cannot play these two videos at the same time. Use Before and After instead.", fontSize = 17.sp, textAlign = TextAlign.Center,
                modifier = Modifier.align(Alignment.Center).clip(RoundedCornerShape(14.dp)).background(Panel).padding(18.dp),
            )
        }
        val play = @Composable { place: Modifier ->
            TextButton(twin::toggle, Modifier.width(84.dp).heightIn(min = 48.dp)) { Text(if (twin.playing) "Pause" else "Play", fontSize = 16.sp, fontWeight = FontWeight.Bold) }
            Slider(twin.at.toFloat(), { twin.drag(it.toInt()) }, place, onValueChangeFinished = twin::drop, valueRange = 0f..maxOf(1, twin.length).toFloat(), colors = SliderDefaults.colors(inactiveTrackColor = Panel))
        }
        val views = @Composable { place: Modifier -> Box(place) { Choice(listOf("Side by side", "One picture"), if (split) 1 else 0) { split = it == 1 } } }
        val speeds = @Composable { place: Modifier -> Box(place) { Choice(listOf("1×", "½×", "¼×"), slow) { slow = it; twin.speed(SPEEDS[it]) } } }
        val leave = @Composable { TextButton(close, Modifier.heightIn(min = 48.dp)) { Text("Close", color = Paper, fontSize = 16.sp) } }
        if (tall) {
            Row(verticalAlignment = Alignment.CenterVertically) { play(Modifier.weight(1f)); leave() }
            Row(Modifier.padding(top = 4.dp), Arrangement.spacedBy(10.dp)) { views(Modifier.weight(3f)); speeds(Modifier.weight(2f)) }
        } else Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            play(Modifier.weight(1f)); Spacer(Modifier.width(12.dp)); views(Modifier.width(236.dp)); Spacer(Modifier.width(8.dp)); speeds(Modifier.width(146.dp)); leave()
        }
    }
}

@Composable
private fun Picture(films: Films, i: Int, name: String, modifier: Modifier) = Box(modifier.semantics { contentDescription = name }) {
    AndroidView({ context ->
        TextureView(context).apply {
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(texture: SurfaceTexture, w: Int, h: Int) { films.show(i, texture) }
                override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean { films.hide(i, texture); return false }
                override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, w: Int, h: Int) {}
                override fun onSurfaceTextureUpdated(texture: SurfaceTexture) {}
            }
        }
    }, Modifier.fillMaxSize())
}

@Composable
private fun Tag(text: String, place: Modifier, corner: Alignment) = Box(place, corner) {
    Text(text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(8.dp).clip(RoundedCornerShape(8.dp)).background(Ink.copy(alpha = .75f)).padding(horizontal = 8.dp, vertical = 3.dp))
}
