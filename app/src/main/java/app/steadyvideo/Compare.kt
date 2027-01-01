package app.steadyvideo

import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.SurfaceTexture
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.net.Uri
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
import kotlinx.coroutines.delay
import kotlin.math.abs

/** Two films that play as one. The second is heard, the silent first is kept beside it. */
private class Twin(context: Context, films: List<Uri>, guess: Float) : AutoCloseable {
    var at by mutableIntStateOf(0); private set
    var length by mutableIntStateOf(0); private set
    var shape by mutableFloatStateOf(guess); private set      // width / height
    var playing by mutableStateOf(true); private set
    var failed by mutableStateOf(false); private set
    private val players = films.map { MediaPlayer() }
    private val surfaces = arrayOfNulls<Surface>(2)
    private val pace = floatArrayOf(1f, 1f)
    private var speed = 1f
    private var prepared = 0
    private var seeking = 0
    private var next = -1                                     // where to go after the seek that is under way
    private var held = false                                  // a finger is on the slider, or the app is not in sight
    private var begun = false
    private var closed = false
    private var since = 0L

    init {
        films.forEachIndexed { i, film ->
            val p = players[i]
            p.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
            p.setOnErrorListener { _, what, extra -> Log.w("Steady", "compare: player $i: $what $extra"); failed = true; true }
            p.setOnPreparedListener {
                prepared++
                if (i == 0) p.setVolume(0f, 0f) else if (p.videoHeight > 0) shape = p.videoWidth.toFloat() / p.videoHeight
                begin()
            }
            p.setOnSeekCompleteListener { arrived() }
            p.setOnCompletionListener { if (playing && !held) seek(0) }
            try { p.setDataSource(context, film); p.prepareAsync() } catch (e: Exception) { Log.w("Steady", "compare", e); failed = true }
        }
    }

    fun show(i: Int, surface: Surface?) {
        if (!closed) players[i].setSurface(surface)
        surfaces[i]?.release(); surfaces[i] = surface
        if (surface != null) { if (begun) seek(at) else begin() }
    }

    private fun begin() {
        if (begun || failed || prepared < 2 || surfaces.any { it == null }) return
        begun = true; length = players.minOf { it.duration }; seek(0)
    }

    /** Both stop, go there, and go on together. */
    private fun seek(ms: Int) {
        if (!begun || failed || closed) return
        at = ms
        if (seeking > 0) { next = ms; return }
        seeking = 2
        for (p in players) { if (p.isPlaying) p.pause(); p.seekTo(ms.toLong(), MediaPlayer.SEEK_CLOSEST) }
    }

    private fun arrived() {
        if (closed || seeking == 0 || --seeking > 0) return
        val ms = next; next = -1
        if (ms >= 0) seek(ms) else run()
    }

    private fun run() {
        if (!playing || held || !begun || failed || closed || seeking > 0) return
        since = SystemClock.elapsedRealtime()
        players[1].setVolume(if (speed == 1f) 1f else 0f, if (speed == 1f) 1f else 0f)
        for (p in players) p.start()
        for (i in 0..1) go(i, speed)
    }

    private fun go(i: Int, pace: Float) {
        if (this.pace[i] == pace) return
        this.pace[i] = pace
        try { players[i].playbackParams = PlaybackParams().setSpeed(pace).setPitch(1f).setAudioFallbackMode(PlaybackParams.AUDIO_FALLBACK_MODE_DEFAULT) }
        catch (e: Exception) { Log.w("Steady", "compare: speed $pace", e) }
    }

    /** When they stop, both show the same moment. */
    fun toggle() { if (!begun || failed) return; playing = !playing; if (playing) run() else seek(players[1].currentPosition) }
    fun drag(ms: Int) { held = true; seek(ms) }
    fun drop() { held = false; run() }
    fun speed(new: Float) { speed = new; if (playing && begun) seek(players[1].currentPosition) }
    fun sleep() { if (begun && !failed && !closed) { held = true; seek(players[1].currentPosition) } }
    fun wake() { if (begun && held) { held = false; seek(at) } }

    private fun where(i: Int): Double {
        val t = players[i].timestamp
        return if (t == null || t.mediaClockRate <= 0) players[i].currentPosition.toDouble()
        else t.anchorMediaTimeUs / 1e3 + (System.nanoTime() - t.anchorSystemNanoTime) / 1e6 * t.mediaClockRate
    }

    /** A little faster or slower until both are at the same moment again. */
    fun tick() {
        if (!playing || held || seeking > 0 || !begun || failed || closed) return
        val ahead = where(0) - where(1)
        at = players[1].currentPosition.coerceIn(0, length)
        Log.d("Steady", "compare: at $at, ahead ${ahead.toInt()}, speed $speed")
        when {
            abs(ahead) > 400 && SystemClock.elapsedRealtime() - since > 3000 -> seek(at)
            abs(ahead) > 15 -> go(0, speed * (1 - ahead / 700).coerceIn(.75, 1.25).toFloat())
            else -> go(0, speed)
        }
    }

    override fun close() { closed = true; players.forEach { it.release() } }
}

private val SPEEDS = listOf(1f, .5f, .25f)

/** The whole screen: the film as it was on the left, the calm one on the right, at the same moment. */
@Composable
fun Compare(before: Uri, after: Uri, tall: Boolean, close: () -> Unit) {
    val activity = LocalActivity.current ?: return
    val twin = remember { Twin(activity, listOf(before, after), if (tall) 9f / 16 else 16f / 9) }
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
    LaunchedEffect(twin) { while (true) { delay(200); twin.tick() } }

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
private fun Picture(twin: Twin, i: Int, name: String, modifier: Modifier) = Box(modifier.semantics { contentDescription = name }) {
    AndroidView({ context ->
        TextureView(context).apply {
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(texture: SurfaceTexture, w: Int, h: Int) = twin.show(i, Surface(texture))
                override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean { twin.show(i, null); return true }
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
