package cc.qualia.depthplay

import android.view.Surface

/** Thin bridge to the native playback engine (libmvcplayer.so). */
object Native {
    init { System.loadLibrary("mvcplayer") }
    external fun create(): Long
    external fun destroy(h: Long)
    external fun open(h: Long, fd: Int, tmpDir: String): Boolean
    external fun error(h: Long): String
    external fun describe(h: Long): String
    external fun cover(h: Long): ByteArray?
    external fun selectTitle(h: Long, title: Int, audio: Int, sub: Int, startMs: Long): Boolean
    external fun setSurfaces(h: Long, surfaces: Array<Surface>?)
    external fun setPlaying(h: Long, playing: Boolean)
    external fun seek(h: Long, ms: Long)
    external fun position(h: Long): Long
    external fun duration(h: Long): Long
    external fun ended(h: Long): Boolean
    external fun setAudioTrack(h: Long, index: Int)
    external fun setSubTrack(h: Long, index: Int)
    external fun setDecoderThreads(h: Long, n: Int)
    external fun setRenderParams(h: Long, mode: Int, swap: Boolean, brightness: Float, convergence: Float,
                                 subDepth: Float, subScale: Float, subShiftY: Float, zoom: Float)
    external fun setSubDelay(h: Long, ms: Int)
    external fun setVolume(h: Long, v: Float)
    external fun ffaCreate(codec: String): Long
    external fun ffaDecode(h: Long, input: java.nio.ByteBuffer, offset: Int, size: Int, out: java.nio.ByteBuffer): Int
    external fun ffaRate(h: Long): Int
    external fun ffaReset(h: Long)
    external fun ffaRelease(h: Long)
    external fun setCursor(h: Long, x: Float, y: Float, on: Boolean)
    external fun stats(h: Long): String
}
