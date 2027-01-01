package app.steadyvideo

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.WindowManager
import android.media.AudioManager
import android.media.MediaPlayer
import android.content.Context
import android.widget.FrameLayout
import android.widget.VideoView
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.PI
import kotlin.math.sin

private val Ink = Color(0xFF0E1420)
private val Panel = Color(0xFF1A2233)
private val Paper = Color(0xFFF4F1EA)
private val Muted = Color(0xFFA9B2C3)
private val Amber = Color(0xFFFFB454)

class MainActivity : ComponentActivity() {
    override fun onCreate(saved: Bundle?) {
        enableEdgeToEdge(SystemBarStyle.dark(0), SystemBarStyle.dark(0))
        super.onCreate(saved)
        if (saved == null) take(intent)
        setContent {
            MaterialTheme(darkColorScheme(primary = Amber, onPrimary = Ink, background = Ink, surface = Ink, onSurface = Paper, onBackground = Paper)) {
                Surface(Modifier.fillMaxSize(), color = Ink, contentColor = Paper) { App() }
            }
        }
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); take(intent) }
    override fun onStart() { super.onStart(); Work.seen = true }
    override fun onStop() { super.onStop(); Work.seen = false }

    /** A video that was shared from the gallery. */
    private fun take(intent: Intent?) {
        @Suppress("DEPRECATION") if (intent?.action == Intent.ACTION_SEND) intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { Work.choose(it) }
    }
}

/** Light, normal, strong: percent per edge. */
private val PRESETS = listOf(4, 7, 11)

private fun Wish.about(): String {
    val how = if (fill) "Nothing is cut. Fills in up to $cut% at each edge" else "Cuts up to $cut% off each edge"
    return when { fix == Fix.Wobble -> "Only corrects the jelly wobble"; cut == 11 && !special -> "$how. For walking and running"; else -> how }
}

@Composable
private fun App() {
    val context = LocalContext.current
    val state by Work.state.collectAsStateWithLifecycle()
    val kept = remember { context.getSharedPreferences("app", Context.MODE_PRIVATE) }
    var wish by remember { mutableStateOf(Wish.of(kept.getString("wish", null))) }
    val want = { w: Wish -> wish = w; kept.edit().putString("wish", w.text()).apply() }
    var options by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(PickVisualMedia()) { if (it != null) Work.choose(it) }
    val pick = { picker.launch(PickVisualMediaRequest(PickVisualMedia.VideoOnly)) }
    var waiting by remember { mutableStateOf<Uri?>(null) }
    val ask = rememberLauncherForActivityResult(RequestPermission()) { waiting?.let { Work.start(context, it, wish) }; waiting = null }
    val start = { film: Uri ->                               // the answer only decides whether a message may appear
        if (Build.VERSION.SDK_INT >= 33) { waiting = film; ask.launch(Manifest.permission.POST_NOTIFICATIONS) } else Work.start(context, film, wish)
    }
    BackHandler(state is State.Ready || state is State.Done || state is State.Failed) { Work.choose(null) }

    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        when (val s = state) {
            State.Start -> {
                Spacer(Modifier.weight(1f))
                Calming(Modifier.fillMaxWidth().height(150.dp))
                Spacer(Modifier.height(36.dp))
                Text("Steady Video", fontSize = 34.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(10.dp))
                Text("Choose a shaky video and get a calm one. It stays on your phone.", color = Muted, fontSize = 17.sp, lineHeight = 24.sp, textAlign = TextAlign.Center)
                Spacer(Modifier.weight(1.3f))
                Big("Choose a video") { pick() }
            }
            is State.Ready -> {
                Player(s.film, Modifier.weight(1f))
                Spacer(Modifier.height(18.dp))
                Choice(listOf("Light", "Normal", "Strong"), PRESETS.indexOf(wish.cut)) { want(wish.copy(cut = PRESETS[it])) }
                Text(wish.about(), color = Muted, modifier = Modifier.padding(vertical = 12.dp))
                Big("Make it steady") { start(s.film) }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    Small("Advanced options") { options = true }
                    Small("Another video") { pick() }
                }
                if (options) Options(wish, want) { options = false }
            }
            is State.Working -> Working(s)
            is State.Done -> {
                var shown by remember(s.steady) { mutableIntStateOf(2) }
                if (shown == 1) Both(s.film, s.steady, s.tall, Modifier.weight(1f)) else Player(if (shown == 2) s.steady else s.film, Modifier.weight(1f))
                Spacer(Modifier.height(18.dp))
                Choice(listOf("Before", "Both", "After"), shown) { shown = it }
                Spacer(Modifier.height(16.dp))
                Text(s.title, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                for (note in s.notes) Text(note, color = Muted, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 4.dp))
                Text("Saved in your gallery, album Steady Video", color = Muted, modifier = Modifier.padding(top = 4.dp))
                Spacer(Modifier.height(16.dp))
                Big("Share") {
                    val send = Intent(Intent.ACTION_SEND).setType("video/mp4").putExtra(Intent.EXTRA_STREAM, s.steady).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    context.startActivity(Intent.createChooser(send, null))
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    Small("Change") { Work.choose(s.film) }
                    Small("Another video") { pick() }
                }
            }
            is State.Failed -> {
                Spacer(Modifier.weight(1f))
                Text("That did not work", fontSize = 26.sp, fontWeight = FontWeight.Bold)
                Text(s.reason, color = Muted, fontSize = 17.sp, lineHeight = 24.sp, modifier = Modifier.padding(top = 12.dp))
                Spacer(Modifier.weight(1f))
                if (s.film != null) Big("Try again") { Work.choose(s.film) }
                Small("Choose another video") { pick() }
            }
        }
    }
}

@Composable
private fun ColumnScope.Working(s: State.Working) {
    val window = (LocalContext.current as? ComponentActivity)?.window
    DisposableEffect(Unit) {
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }
    Spacer(Modifier.weight(1f))
    Calming(Modifier.fillMaxWidth().height(120.dp))
    Spacer(Modifier.height(28.dp))
    Text("${(s.share * 100).toInt()}%", fontSize = 56.sp, fontWeight = FontWeight.Bold)
    Text(if (s.building) "Building the steady video" else "Reading how the camera moved", fontSize = 18.sp, modifier = Modifier.padding(top = 4.dp))
    Spacer(Modifier.height(20.dp))
    LinearProgressIndicator({ s.share }, Modifier.fillMaxWidth().height(6.dp), color = Amber, trackColor = Panel)
    Text(s.left?.let { if (it < 60) "About ${maxOf(5, (it + 4) / 5 * 5)} seconds left" else "About ${(it + 59) / 60} minutes left" } ?: " ", color = Muted, modifier = Modifier.padding(top = 14.dp))
    Spacer(Modifier.weight(1f))
    Text("You can leave the app, the work goes on.", color = Muted)
    Small("Cancel") { Work.stop = true }
}

@Composable
private fun Big(text: String, press: () -> Unit) = Button(press, Modifier.fillMaxWidth().height(58.dp), shape = RoundedCornerShape(16.dp)) {
    Text(text, fontSize = 18.sp, fontWeight = FontWeight.Bold)
}

@Composable
private fun Small(text: String, press: () -> Unit) = TextButton(press, Modifier.padding(top = 6.dp).heightIn(min = 48.dp)) { Text(text, color = Paper, fontSize = 16.sp) }

/** One of a few, side by side. */
@Composable
private fun Choice(titles: List<String>, chosen: Int, choose: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Panel).padding(4.dp).selectableGroup()) {
        titles.forEachIndexed { i, title ->
            Box(
                Modifier.weight(1f).height(46.dp).clip(RoundedCornerShape(11.dp)).background(if (i == chosen) Paper else Panel)
                    .selectable(i == chosen, role = Role.RadioButton) { choose(i) },
                contentAlignment = Alignment.Center,
            ) { Text(title, color = if (i == chosen) Ink else Paper, fontWeight = FontWeight.SemiBold, fontSize = 16.sp) }
        }
    }
}

/** Everything that can be chosen, in a sheet from below. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Options(wish: Wish, want: (Wish) -> Unit, close: () -> Unit) {
    ModalBottomSheet(close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = Ink, contentColor = Paper) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Advanced options", fontSize = 24.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                TextButton({ want(Wish()) }, Modifier.heightIn(min = 48.dp)) { Text("Reset", fontSize = 16.sp) }
            }
            Part("Edges", if (wish.fill) "The whole picture stays. Missing edges are filled from other moments of the video. People crossing the edge can look smeared." else "Zooms in a little. The sharpest and safest result.")
            Choice(listOf("Cut", "Don't cut"), if (wish.fill) 1 else 0) { want(wish.copy(fill = it == 1)) }
            Part(if (wish.fill) "Fill in at most ${wish.cut}% at each edge" else "Cut at most ${wish.cut}% off each edge", "More gives a calmer video. It never uses more than it needs.")
            Slider(wish.cut.toFloat(), { want(wish.copy(cut = Math.round(it))) }, valueRange = 1f..15f, steps = 13, colors = SliderDefaults.colors(inactiveTrackColor = Panel))
            Part("Correct", when (wish.fix) {
                Fix.Both -> "The shaking and the jelly wobble."
                Fix.Shake -> "Only the shaking. Fast movement may still look like jelly."
                Fix.Wobble -> "Only the jelly look of fast movement. The video shakes as before."
            })
            Choice(listOf("Both", "Only shake", "Only wobble"), wish.fix.ordinal) { want(wish.copy(fix = Fix.entries[it])) }
            if (wish.fix != Fix.Wobble) {
                Part("Camera movement", if (wish.own) "Follows your own turns closely and only takes out the trembling." else "As calm as the edges allow, like a camera on rails.")
                Choice(listOf("Calmest", "Keep mine"), if (wish.own) 1 else 0) { want(wish.copy(own = it == 1)) }
            }
            Spacer(Modifier.height(14.dp))
            Flip("Sharper picture", "Makes up for the little zoom", wish.sharper) { want(wish.copy(sharper = it)) }
            Flip("Best quality", "The file gets almost twice as large", wish.best) { want(wish.copy(best = it)) }
            Spacer(Modifier.height(14.dp))
            Big("Done", close)
        }
    }
}

@Composable
private fun Part(title: String, about: String) {
    Text(title, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 20.dp))
    Text(about, color = Muted, fontSize = 15.sp, lineHeight = 20.sp, modifier = Modifier.padding(top = 2.dp, bottom = 8.dp))
}

@Composable
private fun Flip(title: String, about: String, on: Boolean, flip: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(on, role = Role.Switch, onValueChange = flip).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) { Text(title, fontSize = 17.sp, fontWeight = FontWeight.SemiBold); Text(about, color = Muted, fontSize = 15.sp) }
        Switch(on, null)
    }
}

/** Two players that start and stop together. */
private class Duo {
    private val ready = mutableSetOf<VideoView>()
    fun ready(video: VideoView) { ready += video; if (ready.size == 2) ready.forEach { it.seekTo(0); it.start() } }
    fun tap() { val play = ready.none { it.isPlaying }; ready.forEach { if (play) it.start() else it.pause() } }
}

/** Before and after at the same time, with the sound of one. */
@Composable
private fun Both(before: Uri, after: Uri, tall: Boolean, modifier: Modifier) {
    val duo = remember(before, after) { Duo() }
    val one = @Composable { title: String, film: Uri, loud: Boolean, place: Modifier ->
        Column(place, horizontalAlignment = Alignment.CenterHorizontally) {
            Text(title, color = Muted, fontSize = 14.sp, modifier = Modifier.padding(bottom = 4.dp))
            Player(film, Modifier.weight(1f), duo, loud)
        }
    }
    if (tall) Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        one("Before", before, false, Modifier.weight(1f)); one("After", after, true, Modifier.weight(1f))
    } else Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        one("Before", before, false, Modifier.weight(1f)); one("After", after, true, Modifier.weight(1f))
    }
}

/** Plays a video again and again. Another film goes on at the same place, to compare. A tap pauses. */
@Composable
private fun Player(film: Uri, modifier: Modifier, duo: Duo? = null, loud: Boolean = true) {
    AndroidView(
        factory = { context ->
            val video = VideoView(context)
            video.setOnClickListener { if (duo != null) duo.tap() else if (video.isPlaying) video.pause() else video.start() }
            if (duo != null) video.setAudioFocusRequest(AudioManager.AUDIOFOCUS_NONE)  // or one would silence the other
            video.setOnErrorListener { _, _, _ -> true }     // no system message on top of ours
            FrameLayout(context).apply { addView(video, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER)) }
        },
        modifier = modifier.fillMaxWidth(),
        update = { frame ->
            val video = frame.getChildAt(0) as VideoView
            if (video.tag != film) {
                val at = if (video.tag == null) 0 else video.currentPosition
                video.tag = film
                video.setOnPreparedListener { player: MediaPlayer ->
                    player.isLooping = true
                    if (!loud) player.setVolume(0f, 0f)
                    if (duo != null) duo.ready(video) else { if (at > 0) video.seekTo(at); video.start() }
                }
                video.setVideoURI(film)
            }
        },
        onRelease = { (it.getChildAt(0) as VideoView).stopPlayback() },
    )
}

/** A shaking line that becomes calm. */
@Composable
private fun Calming(modifier: Modifier) {
    val move by rememberInfiniteTransition(label = "line").animateFloat(0f, 1f, infiniteRepeatable(tween(2600, easing = LinearEasing)), label = "line")
    Canvas(modifier) {
        val line = Path()
        for (i in 0..240) {
            val x = i / 240f
            val calm = ((.62f - x) / .5f).coerceIn(0f, 1f).let { it * it * (3 - 2 * it) }
            val wave = sin((x * 9 - move * 2) * 2 * PI) * .6 + sin((x * 17 - move * 3) * 2 * PI) * .4
            val y = size.height / 2 + (wave * calm).toFloat() * size.height * .42f
            if (i == 0) line.moveTo(0f, y) else line.lineTo(x * size.width, y)
        }
        drawPath(line, Amber, style = Stroke(5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}
