package app.steadyvideo

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.WindowManager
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
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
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

@Composable
private fun App() {
    val context = LocalContext.current
    val state by Work.state.collectAsStateWithLifecycle()
    var strength by rememberSaveable { mutableStateOf(Strength.Normal) }
    val picker = rememberLauncherForActivityResult(PickVisualMedia()) { if (it != null) Work.choose(it) }
    val pick = { picker.launch(PickVisualMediaRequest(PickVisualMedia.VideoOnly)) }
    var waiting by remember { mutableStateOf<Uri?>(null) }
    val ask = rememberLauncherForActivityResult(RequestPermission()) { waiting?.let { Work.start(context, it, strength) }; waiting = null }
    val start = { film: Uri ->                               // the answer only decides whether a message may appear
        if (Build.VERSION.SDK_INT >= 33) { waiting = film; ask.launch(Manifest.permission.POST_NOTIFICATIONS) } else Work.start(context, film, strength)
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
                Text("Choose a shaky video and get a calm one. It stays on your phone.", color = Muted, fontSize = 17.sp, lineHeight = 24.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                Spacer(Modifier.weight(1.3f))
                Big("Choose a video") { pick() }
            }
            is State.Ready -> {
                Player(s.film, Modifier.weight(1f))
                Spacer(Modifier.height(18.dp))
                Choice(Strength.entries.map { it.title }, strength.ordinal) { strength = Strength.entries[it] }
                Text(strength.about, color = Muted, modifier = Modifier.padding(vertical = 12.dp))
                Big("Make it steady") { start(s.film) }
                Small("Choose another video") { pick() }
            }
            is State.Working -> Working(s)
            is State.Done -> {
                var after by remember(s.steady) { mutableIntStateOf(1) }
                Player(if (after == 1) s.steady else s.film, Modifier.weight(1f))
                Spacer(Modifier.height(18.dp))
                Choice(listOf("Before", "After"), after) { after = it }
                Spacer(Modifier.height(16.dp))
                Text(if (s.less > 0) "${s.less}% less shaking" else "This video was already steady", fontSize = 24.sp, fontWeight = FontWeight.Bold)
                Text("Saved in your gallery, album Steady Video", color = Muted, modifier = Modifier.padding(top = 4.dp))
                if (s.more) Text("Still too much movement? Press Other strength and choose Strong.", color = Muted, modifier = Modifier.padding(top = 4.dp))
                if (s.silent) Text("The sound of this video could not be copied.", color = Amber, modifier = Modifier.padding(top = 4.dp))
                if (s.lost) Text("Parts are too dark or blurred to follow, so they may still shake.", color = Amber, modifier = Modifier.padding(top = 4.dp))
                Spacer(Modifier.height(16.dp))
                Big("Share") {
                    val send = Intent(Intent.ACTION_SEND).setType("video/mp4").putExtra(Intent.EXTRA_STREAM, s.steady).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    context.startActivity(Intent.createChooser(send, null))
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    Small("Other strength") { Work.choose(s.film) }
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

/** Plays a video again and again. Another film goes on at the same place, to compare. A tap pauses. */
@Composable
private fun Player(film: Uri, modifier: Modifier) {
    AndroidView(
        factory = { context ->
            val video = VideoView(context)
            video.setOnClickListener { if (video.isPlaying) video.pause() else video.start() }
            video.setOnErrorListener { _, _, _ -> true }     // no system message on top of ours
            FrameLayout(context).apply { addView(video, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER)) }
        },
        modifier = modifier.fillMaxWidth(),
        update = { frame ->
            val video = frame.getChildAt(0) as VideoView
            if (video.tag != film) {
                val at = if (video.tag == null) 0 else video.currentPosition
                video.tag = film
                video.setOnPreparedListener { it.isLooping = true; if (at > 0) video.seekTo(at); video.start() }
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
