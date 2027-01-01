package app.steadyvideo

import java.nio.ByteBuffer
import java.nio.FloatBuffer

/** The functions of steady.cpp. */
object Core {
    init { System.loadLibrary("steady") }
    @JvmStatic external fun create(width: Int, height: Int): Long
    @JvmStatic external fun free(study: Long)
    @JvmStatic external fun add(study: Long, grey: ByteBuffer, width: Int, height: Int, seconds: Double)
    @JvmStatic external fun finish(study: Long)
    @JvmStatic external fun plan(study: Long, crop: Double, fill: Boolean, shake: Boolean, wobble: Boolean, follow: Boolean): DoubleArray
    @JvmStatic external fun mesh(study: Long, frame: Int, camera: Int, columns: Int, rows: Int, out: FloatBuffer)
    @JvmStatic external fun past(study: Long, camera: Int, columns: Int, rows: Int, out: FloatBuffer)
    @JvmStatic external fun opening(study: Long): Int
}

/** What is to be corrected. */
enum class Fix { Both, Shake, Wobble }

/** What the user wants. [cut]: how many percent of each edge may go, or be filled in. */
data class Wish(
    val cut: Int = 7, val fill: Boolean = false, val fix: Fix = Fix.Both, val own: Boolean = false, val sharper: Boolean = false, val best: Boolean = false,
) {
    /** As one line of text, to keep and to hand on. */
    fun text() = "$cut $fill $fix $own $sharper $best"
    val special get() = this != Wish(cut)

    companion object {
        fun of(text: String?) = runCatching {
            text!!.split(' ').let { Wish(it[0].toInt().coerceIn(1, 15), it[1].toBoolean(), Fix.valueOf(it[2]), it[3].toBoolean(), it[4].toBoolean(), it[5].toBoolean()) }
        }.getOrDefault(Wish())
    }
}

/** What was found out about one film. Kept, so that another strength does not need the first half of the work again. */
class Study(film: Film) : AutoCloseable {
    private var self = Core.create(film.width, film.height)
    val times = ArrayList<Long>()

    fun add(grey: ByteBuffer, width: Int, height: Int, micros: Long) { times += micros; Core.add(self, grey, width, height, micros / 1e6) }
    fun finish() = Core.finish(self)
    fun frame(micros: Long) = times.binarySearch(micros).let { if (it < 0) -it - 1 else it }.coerceIn(0, times.size - 1)
    /** Where the new picture [camera] finds its spots in the filmed picture [frame]. */
    fun mesh(frame: Int, camera: Int, out: FloatBuffer) = Core.mesh(self, frame, camera, MESH, MESH, out)
    /** Where the new picture [camera] finds its spots in the new picture before it. */
    fun past(camera: Int, out: FloatBuffer) = Core.past(self, camera, MESH, MESH, out)
    /** How many pictures from the start can help to fill the edges of the first. */
    fun opening() = Core.opening(self)
    fun plan(wish: Wish) = Core.plan(self, wish.cut * .02, wish.fill, wish.fix != Fix.Wobble, wish.fix != Fix.Shake, wish.own).let { Plan(it[0], it[1], it[2], it[3], it[5]) }
    override fun close() { if (self != 0L) Core.free(self); self = 0 }

    companion object { const val MESH = 32 }
}

/** [crop]: the share of width and height that goes. [before] and [after]: sudden movement in pixels per picture. */
class Plan(val crop: Double, before: Double, after: Double, readout: Double, val followed: Double) {
    val wobbled = readout != 0.0
    val less = if (before < 0.15) 0 else ((1 - after / before) * 100).toInt().coerceIn(0, 99)
}
