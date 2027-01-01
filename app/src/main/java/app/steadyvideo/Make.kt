package app.steadyvideo

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.roundToInt

/** The user pressed Cancel. */
class Stopped : Exception()

/** First half: looks at every picture and finds out how the camera moved. */
fun study(film: Film, stopped: () -> Boolean, progress: (Float) -> Unit): Study {
    val scale = minOf(1f, 640f / max(film.width, film.height))
    val w = (film.width * scale).toInt() / 4 * 4
    val h = (film.height * scale / 2).roundToInt() * 2
    val study = Study(film)
    val core = Executors.newSingleThreadExecutor()           // the core works while the next picture is being read
    val free = ArrayBlockingQueue<ByteBuffer>(4).apply { repeat(4) { add(ByteBuffer.allocateDirect(w * h)) } }
    try {
        Gl(null).use { gl ->
            film.play(gl.picture) { micros, matrix ->
                if (stopped()) throw Stopped()
                val grey = free.take()
                gl.small(matrix, w, h, grey)
                core.execute { study.add(grey, w, h, micros); free.add(grey) }
                if (film.micros > 0) progress((micros.toFloat() / film.micros).coerceIn(0f, 1f))
                true
            }
        }
        core.shutdown()
        core.awaitTermination(1, TimeUnit.MINUTES)
        if (study.times.size < 5) throw Trouble("This video is too short.")
        study.finish()
        return study
    } catch (e: Throwable) {
        core.shutdown(); core.awaitTermination(1, TimeUnit.MINUTES); study.close(); throw e
    }
}

/** Second half: draws every picture as the calm camera would have filmed it. Gives back whether the sound came along. */
fun build(film: Film, study: Study, wish: Wish, target: FileDescriptor, stopped: () -> Boolean, progress: (Float) -> Unit): Boolean {
    val writer = Writer(film, study.times.size * 1e6 / max(1, study.times.last() - study.times.first()), if (wish.best) 1.8 else 1.0, target)
    try {
        val mesh = floats((Study.MESH + 1) * (Study.MESH + 1) * 2)
        val past = floats((Study.MESH + 1) * (Study.MESH + 1) * 2)
        val extra = if (wish.sharper) .6f else 0f
        val w = writer.width; val h = writer.height
        Gl(writer.surface).use { gl ->
            if (wish.fill) {                                 // the first picture has no past: its edges come from what follows
                val opening = study.opening()
                study.past(0, past)
                var at = 0
                film.play(gl.picture) { _, matrix ->
                    if (stopped()) throw Stopped()
                    study.mesh(at, 0, mesh)
                    gl.blend(matrix, mesh, past, w, h, under = true)
                    ++at < opening
                }
            }
            film.play(gl.picture) { micros, matrix ->
                if (stopped()) throw Stopped()
                writer.check()
                val frame = study.frame(micros)
                study.mesh(frame, frame, mesh)
                if (wish.fill) {
                    study.past(frame, past)
                    gl.blend(matrix, mesh, past, w, h, under = false)
                    gl.drawBlended(w, h, micros, extra)
                } else gl.draw(matrix, mesh, w, h, micros, extra)
                if (film.micros > 0) progress((micros.toFloat() / film.micros).coerceIn(0f, 1f))
                true
            }
            writer.finish()
        }
        return writer.sounds
    } finally { writer.close() }
}

/** Encodes what is drawn on [surface] and writes it with the film's own sound into an MP4 file. */
private class Writer(film: Film, rate: Double, quality: Double, target: FileDescriptor) : MediaCodec.Callback(), AutoCloseable {
    var width = 0; private set
    var height = 0; private set
    var sounds = true; private set
    private val codec: MediaCodec
    val surface: android.view.Surface
    private val desk = HandlerThread("writer").apply { start() }
    private val muxer = MediaMuxer(target, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).apply { setOrientationHint((film.turned % 360 + 360) % 360) }
    private val sound: Pair<MediaExtractor, MediaFormat>? = film.open("audio/")
    private val bytes = ByteBuffer.allocateDirect(1 shl 20)
    private val info = MediaCodec.BufferInfo()
    private val done = CountDownLatch(1)
    @Volatile private var trouble: Throwable? = null
    private var picture = -1
    private var voice = -1
    private var heard = 0
    private var started = false

    init {
        val from = film.format.getString(MediaFormat.KEY_MIME)
        val kinds = (if (from == HEVC) listOf(HEVC, AVC) else listOf(AVC))
        val encoders = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { it.isEncoder }.sortedBy { if (it.isHardwareAccelerated) 0 else 1 }
        var ready: MediaCodec? = null
        // The same size and kind as the film. Smaller only if this phone can read it but not write it.
        search@ for (scale in floatArrayOf(1f, .75f, 2 / 3f, .5f, 1 / 3f)) for (kind in kinds) for (encoder in encoders) {
            if (encoder.supportedTypes.none { it.equals(kind, true) }) continue
            val can = encoder.getCapabilitiesForType(kind)
            val size = can.videoCapabilities ?: continue
            val w = (film.width * scale).toInt() / size.widthAlignment * size.widthAlignment
            val h = (film.height * scale).toInt() / size.heightAlignment * size.heightAlignment
            if (w == 0 || h == 0 || !size.isSizeSupported(w, h)) continue
            val least = w * h * rate.coerceAtMost(60.0) * if (kind == HEVC) .07 else .11
            val own = film.bitrate * 1.1 * scale * scale * if (from == HEVC && kind == AVC) 1.6 else 1.0
            for (attempt in 0..1) {
                val format = MediaFormat.createVideoFormat(kind, w, h).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, size.bitrateRange.clamp((max(least, own) * quality).coerceAtMost(200e6).toInt()))
                    setInteger(MediaFormat.KEY_FRAME_RATE, rate.roundToInt().coerceIn(1, 240))
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                    setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                    setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                    val standard = if (film.format.containsKey(MediaFormat.KEY_COLOR_STANDARD)) film.format.getInteger(MediaFormat.KEY_COLOR_STANDARD) else 0
                    setInteger(MediaFormat.KEY_COLOR_STANDARD, if (standard in listOf(MediaFormat.COLOR_STANDARD_BT601_PAL, MediaFormat.COLOR_STANDARD_BT601_NTSC)) standard else MediaFormat.COLOR_STANDARD_BT709)
                    if (attempt == 0) {                      // better and faster where the phone knows how
                        setInteger(MediaFormat.KEY_PRIORITY, 1)
                        can.profileLevels.filter { kind == AVC && it.profile == CodecProfileLevel.AVCProfileHigh }.maxOfOrNull { it.level }?.let {
                            setInteger(MediaFormat.KEY_PROFILE, CodecProfileLevel.AVCProfileHigh); setInteger(MediaFormat.KEY_LEVEL, it)
                        }
                    }
                }
                val codec = MediaCodec.createByCodecName(encoder.name)
                try {
                    codec.setCallback(this, Handler(desk.looper))
                    codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    ready = codec; width = w; height = h
                    Log.i("Steady", "encoder ${encoder.name} $format")
                    break@search
                } catch (e: Exception) { Log.w("Steady", "${encoder.name} refused $format", e); codec.release() }
            }
        }
        codec = ready ?: run { release(); throw Trouble("This phone cannot write videos of this size.") }
        surface = codec.createInputSurface()
        codec.start()
    }

    fun check() { trouble?.let { throw it } }

    /** After the last picture: waits until everything is in the file. */
    fun finish() {
        codec.signalEndOfInputStream()
        if (!done.await(60, TimeUnit.SECONDS)) throw Trouble("The phone's video writer stopped answering. Try again.")
        check()
        muxer.stop()
        started = false
    }

    override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit
    override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) { trouble = e; done.countDown() }
    override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) = guarded {
        picture = muxer.addTrack(format)
        if (sound != null) try { voice = muxer.addTrack(sound.second) } catch (e: Exception) { Log.w("Steady", "sound", e); sounds = false }
        muxer.start(); started = true
    }
    override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) = guarded {
        val last = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
            listen(info.presentationTimeUs)
            muxer.writeSampleData(picture, codec.getOutputBuffer(index)!!, info)
        }
        codec.releaseOutputBuffer(index, false)
        if (last) { listen(Long.MAX_VALUE); if (sound != null && heard == 0) sounds = false; done.countDown() }
    }

    /** Copies the sound up to this moment, as it is. What lies before the film's start (a negative time) is not heard. */
    private fun listen(until: Long) {
        val from = sound?.first ?: return
        while (voice >= 0 && from.sampleTrackIndex >= 0 && from.sampleTime <= until) {
            val size = from.readSampleData(bytes, 0)
            if (size > 0 && from.sampleTime >= 0) {
                info.set(0, size, from.sampleTime, MediaCodec.BUFFER_FLAG_KEY_FRAME)
                muxer.writeSampleData(voice, bytes, info)
                heard++
            }
            if (!from.advance()) break
        }
    }

    private fun guarded(what: () -> Unit) { if (trouble == null) try { what() } catch (e: Throwable) { trouble = e; done.countDown() } }

    private fun release() { desk.quitSafely(); runCatching { desk.join(5000) }; sound?.first?.release(); runCatching { muxer.release() } }
    override fun close() {
        runCatching { codec.stop() }; codec.release(); surface.release()
        if (started) runCatching { muxer.stop() }
        release()
    }

    private companion object { const val AVC = MediaFormat.MIMETYPE_VIDEO_AVC; const val HEVC = MediaFormat.MIMETYPE_VIDEO_HEVC }
}
