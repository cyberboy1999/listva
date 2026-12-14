package dev.listva

import android.graphics.ImageFormat
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.sin

class PlaybackTest {
    private val instrumentation=InstrumentationRegistry.getInstrumentation()
    private val context=instrumentation.targetContext

    @Test fun wavTonePlaysAfterSourceDeletion() =
        exercise(".wav",C.TRACK_TYPE_AUDIO,setOf("audio/wav","audio/x-wav","audio/wave"),::tone)

    @Test fun mp4FramesPlayAfterSourceDeletion() =
        exercise(".mp4",C.TRACK_TYPE_VIDEO,setOf("video/mp4"),::video)

    private fun exercise(extension:String,track:Int,types:Set<String>,generate:(File)->Unit) {
        val source=context.temp(extension)
        var created:File?=null
        try {
            generate(source)
            val hash=MessageDigest.getInstance("SHA-256").digest(source.readBytes())
                .joinToString("") { "%02x".format(it) }
            val destination=File(context.filesDir,"media/$hash")
            if(!destination.exists()) created=destination
            val a=runBlocking(Dispatchers.IO){ ingest(context,source.uri(context)){} }
            assertTrue("Unexpected MIME ${a.type}",a.type in types)
            assertEquals(hash,a.hash)
            assertTrue(source.delete())
            assertTrue(a.file(context).isFile)
            assertTrue(a.file(context).extension.isEmpty())
            play(a.file(context),track)
        } finally {
            source.delete()
            created?.delete()
        }
    }

    private fun play(file:File,track:Int) {
        val finished=CountDownLatch(1)
        var failure:PlaybackException?=null
        var selected=false
        var rendered=false
        var elapsed=0L
        var player:ExoPlayer?=null
        var sink:ImageReader?=null
        try {
            instrumentation.runOnMainSync {
                val p=ExoPlayer.Builder(context).build()
                player=p
                p.volume=0f
                if(track==C.TRACK_TYPE_VIDEO) {
                    val reader=ImageReader.newInstance(320,240,ImageFormat.PRIVATE,3)
                    sink=reader
                    reader.setOnImageAvailableListener({ it.acquireLatestImage()?.close() },Handler(Looper.getMainLooper()))
                    p.setVideoSurface(reader.surface)
                }
                p.addListener(object:Player.Listener {
                    override fun onRenderedFirstFrame() { rendered=true }
                    override fun onPlayerError(error:PlaybackException) {
                        failure=error
                        finished.countDown()
                    }
                    override fun onPlaybackStateChanged(playbackState:Int) {
                        if(playbackState==Player.STATE_READY) {
                            selected=p.currentTracks.groups.any { it.type==track && it.isSelected }
                        }
                        if(playbackState==Player.STATE_ENDED) {
                            elapsed=p.currentPosition
                            finished.countDown()
                        }
                    }
                })
                // Same extensionless local URI as the production viewer. No network or audio focus.
                p.setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
                p.prepare()
                p.play()
            }
            assertTrue("Media3 timeout",finished.await(25,TimeUnit.SECONDS))
            failure?.let { throw AssertionError("Playback failed: ${it.errorCodeName}",it) }
            assertTrue("Expected track was not selected",selected)
            assertTrue("Playback advanced only $elapsed ms",elapsed>=700)
            if(track==C.TRACK_TYPE_VIDEO) assertTrue("No video frame rendered",rendered)
        } finally {
            instrumentation.runOnMainSync {
                player?.release()
                sink?.setOnImageAvailableListener(null,null)
                sink?.close()
            }
        }
    }

    private fun tone(file:File) {
        val rate=44100
        val data=ByteBuffer.allocate(44+2*rate).order(ByteOrder.LITTLE_ENDIAN)
        data.put("RIFF".toByteArray()).putInt(36+rate*2).put("WAVEfmt ".toByteArray())
        data.putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate*2).putShort(2).putShort(16)
        data.put("data".toByteArray()).putInt(rate*2)
        repeat(rate){ i -> data.putShort((sin(2*PI*440*i/rate)*12000).toInt().toShort()) }
        file.writeBytes(data.array())
    }

    private fun video(file:File) {
        val w=320
        val h=240
        val fps=15
        val format=MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC,w,h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT,MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_FRAME_RATE,fps)
            setInteger(MediaFormat.KEY_BIT_RATE,320000)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL,1)
        }
        val name=requireNotNull(MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(format)) {
            "No AVC encoder for flexible YUV420"
        }
        val codec=MediaCodec.createByCodecName(name)
        try {
            codec.configure(format,null,null,MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val mux=MediaMuxer(file.absolutePath,MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            try {
                var track=-1
                var frame=0
                val info=MediaCodec.BufferInfo()
                val deadline=SystemClock.elapsedRealtime()+20000L
                val y=ByteArray(w*h)
                val uv=ByteArray(w*h/2){128.toByte()}
                while(true) {
                    check(SystemClock.elapsedRealtime()<deadline){"Encoder timeout"}
                    if(frame<=fps) {
                        val input=codec.dequeueInputBuffer(10000)
                        if(input>=0) {
                            val pts=frame*1000000L/fps
                            if(frame==fps) {
                                codec.queueInputBuffer(input,0,0,pts,MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            } else {
                                // A moving vertical bar with neutral chroma works for both I420 and NV12.
                                y.fill(48)
                                repeat(h) { row ->
                                    val x=row*w+frame*16
                                    y.fill(210.toByte(),x,x+32)
                                }
                                val buffer=requireNotNull(codec.getInputBuffer(input))
                                buffer.clear()
                                buffer.put(y).put(uv)
                                codec.queueInputBuffer(input,0,y.size+uv.size,pts,0)
                            }
                            frame++
                        }
                    }
                    val output=codec.dequeueOutputBuffer(info,10000)
                    if(output==MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        track=mux.addTrack(codec.outputFormat)
                        mux.start()
                    } else if(output>=0) {
                        try {
                            if(info.size>0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG==0) {
                                check(track>=0)
                                mux.writeSampleData(track,requireNotNull(codec.getOutputBuffer(output)),info)
                            }
                        } finally { codec.releaseOutputBuffer(output,false) }
                        if(info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM!=0) break
                    }
                }
                mux.stop()
            } finally { mux.release() }
        } finally { codec.release() }
    }
}
