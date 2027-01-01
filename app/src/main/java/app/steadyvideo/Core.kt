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
    @JvmStatic external fun plan(study: Long, crop: Double): DoubleArray
    @JvmStatic external fun mesh(study: Long, frame: Int, columns: Int, rows: Int, out: FloatBuffer)
}

/** What was found out about one film. Kept, so that another strength does not need the first half of the work again. */
class Study(film: Film) : AutoCloseable {
    private var self = Core.create(film.width, film.height)
    val times = ArrayList<Long>()

    fun add(grey: ByteBuffer, width: Int, height: Int, micros: Long) { times += micros; Core.add(self, grey, width, height, micros / 1e6) }
    fun finish() = Core.finish(self)
    fun mesh(micros: Long, out: FloatBuffer) {
        val at = times.binarySearch(micros)
        Core.mesh(self, (if (at < 0) -at - 1 else at).coerceIn(0, times.size - 1), MESH, MESH, out)
    }
    fun plan(crop: Double) = Core.plan(self, crop).let { Plan(it[0], it[1], it[2], it[5]) }
    override fun close() { if (self != 0L) Core.free(self); self = 0 }

    companion object { const val MESH = 32 }
}

/** [crop]: the share of width and height that goes. [before] and [after]: sudden movement in pixels per picture. */
class Plan(val crop: Double, before: Double, after: Double, val followed: Double) {
    val less = if (before < 0.15) 0 else ((1 - after / before) * 100).toInt().coerceIn(0, 99)
}
