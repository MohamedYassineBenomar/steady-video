package app.steadyvideo

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.provider.OpenableColumns
import android.view.Surface
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/** A reason to stop that can be shown as it is. */
class Trouble(message: String) : Exception(message)

/** A film on the phone. Width and height are those of the stored picture, before it is [turned] upright. */
class Film(private val context: Context, val uri: Uri) {
    val width: Int
    val height: Int
    val turned: Int
    val micros: Long
    val bitrate: Int
    val name: String
    val format: MediaFormat

    init {
        val (source, video) = open("video/") ?: throw Trouble("There is no video in this file.")
        source.release()
        format = video
        width = video.getInteger(MediaFormat.KEY_WIDTH)
        height = video.getInteger(MediaFormat.KEY_HEIGHT)
        val about = MediaMetadataRetriever()
        try {
            about.setDataSource(context, uri)
            fun number(key: Int) = about.extractMetadata(key)?.toLongOrNull() ?: 0
            turned = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION).toInt()
            micros = number(MediaMetadataRetriever.METADATA_KEY_DURATION) * 1000
            bitrate = number(MediaMetadataRetriever.METADATA_KEY_BITRATE).toInt()
        } finally { about.release() }
        name = if (uri.scheme == "file") java.io.File(uri.path!!).nameWithoutExtension else runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull()?.substringBeforeLast('.')?.take(80)
            ?.takeIf { !it.all(Char::isDigit) }  // Android's video picker gives just a number
            ?: java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.ROOT).format(java.util.Date())
    }

    /** The first track of this kind ("video/" or "audio/"), ready to be read. */
    fun open(kind: String): Pair<MediaExtractor, MediaFormat>? {
        val source = MediaExtractor()
        try {
            context.contentResolver.openAssetFileDescriptor(uri, "r")!!.use { source.setDataSource(it) }
            for (i in 0 until source.trackCount) {
                val format = source.getTrackFormat(i)
                if (format.getString(MediaFormat.KEY_MIME)?.startsWith(kind) == true) { source.selectTrack(i); return source to format }
            }
        } catch (e: Exception) { source.release(); throw e }
        source.release()
        return null
    }

    /** Shows every picture in turn in [texture] of the calling thread's GL context, until [look] says no. */
    fun play(texture: Int, look: (micros: Long, matrix: FloatArray) -> Boolean) {
        val (source, format) = open("video/")!!
        val ear = HandlerThread("pictures").apply { start() }
        val arrived = Semaphore(0)
        val pictures = SurfaceTexture(texture).apply { setOnFrameAvailableListener({ arrived.release() }, Handler(ear.looper)) }
        val surface = Surface(pictures)
        var codec: MediaCodec? = null
        try {
            format.setInteger(MediaFormat.KEY_ROTATION, 0)  // the new film is turned the same way, not its pictures
            val transfer = if (format.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) format.getInteger(MediaFormat.KEY_COLOR_TRANSFER) else 0
            if (Build.VERSION.SDK_INT >= 31 && (transfer == MediaFormat.COLOR_TRANSFER_HLG || transfer == MediaFormat.COLOR_TRANSFER_ST2084))
                format.setInteger(MediaFormat.KEY_COLOR_TRANSFER_REQUEST, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
            codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            codec.configure(format, surface, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            val matrix = FloatArray(16)
            var fed = false
            var idle = 0
            while (true) {
                while (!fed) {
                    val slot = codec.dequeueInputBuffer(0)
                    if (slot < 0) break
                    val size = source.readSampleData(codec.getInputBuffer(slot)!!, 0)
                    if (size < 0) { codec.queueInputBuffer(slot, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); fed = true }
                    else { codec.queueInputBuffer(slot, 0, size, source.sampleTime, 0); source.advance() }
                }
                val slot = codec.dequeueOutputBuffer(info, 10_000)
                if (slot < 0) { if (slot == MediaCodec.INFO_TRY_AGAIN_LATER && ++idle > 1500) throw Trouble("This video could not be read to the end."); continue }
                idle = 0
                val picture = info.size > 0
                codec.releaseOutputBuffer(slot, picture)
                if (picture) {
                    if (!arrived.tryAcquire(10, TimeUnit.SECONDS)) throw Trouble("The phone's video reader stopped answering. Try again.")
                    pictures.updateTexImage()
                    pictures.getTransformMatrix(matrix)
                    if (!look(info.presentationTimeUs, matrix)) break
                }
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            }
        } finally {
            runCatching { codec?.stop() }
            codec?.release(); surface.release(); pictures.release(); ear.quitSafely(); source.release()
        }
    }
}
