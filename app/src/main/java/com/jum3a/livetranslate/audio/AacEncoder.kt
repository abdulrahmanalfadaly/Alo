package com.jum3a.livetranslate.audio

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.io.IOException
import java.nio.ByteOrder
import kotlin.math.min

/**
 * Compresses speech for upload: 16-bit mono PCM → AAC in an .m4a file, about 8× smaller than WAV.
 * Uses the phone's own encoder. Throws if it can't, and the caller sends WAV instead.
 */
object AacEncoder {
    const val BIT_RATE = 32_000

    fun encode(pcm: ShortArray, sampleRate: Int, tmpDir: File, bitRate: Int = BIT_RATE): ByteArray {
        tmpDir.mkdirs()
        val file = File.createTempFile("speech", ".m4a", tmpDir)
        try {
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16 * 1024)
            }
            val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            val muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var track = -1
            var muxing = false
            var written = 0
            try {
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                codec.start()
                val info = MediaCodec.BufferInfo()
                var inPos = 0
                var inputDone = false
                var outputDone = false
                val deadline = System.nanoTime() + 15_000_000_000L
                // Fill every free input buffer and collect every finished frame on each pass, waiting
                // only when the encoder has nothing ready. (Taking one frame per 10 ms wait made a
                // 13-second piece take about 3 seconds to compress.)
                while (!outputDone) {
                    if (System.nanoTime() > deadline) throw IOException("AAC encoder timed out")
                    var fed = false
                    while (!inputDone) {
                        val inIndex = codec.dequeueInputBuffer(0)
                        if (inIndex < 0) break
                        val buf = codec.getInputBuffer(inIndex) ?: throw IOException("No encoder input buffer")
                        buf.clear()
                        val n = min(buf.remaining() / 2, pcm.size - inPos)
                        val ptsUs = inPos * 1_000_000L / sampleRate
                        if (n <= 0) {
                            codec.queueInputBuffer(inIndex, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            buf.order(ByteOrder.nativeOrder()).asShortBuffer().put(pcm, inPos, n)
                            codec.queueInputBuffer(inIndex, 0, n * 2, ptsUs, 0)
                            inPos += n
                        }
                        fed = true
                    }
                    var outIndex = codec.dequeueOutputBuffer(info, if (fed) 0L else 2_000L)
                    while (outIndex != MediaCodec.INFO_TRY_AGAIN_LATER && !outputDone) {
                        if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            track = muxer.addTrack(codec.outputFormat)
                            muxer.start()
                            muxing = true
                        } else if (outIndex >= 0) {
                            val out = codec.getOutputBuffer(outIndex)
                            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                            if (info.size > 0 && muxing && out != null) {
                                out.position(info.offset)
                                out.limit(info.offset + info.size)
                                muxer.writeSampleData(track, out, info)
                                written++
                            }
                            codec.releaseOutputBuffer(outIndex, false)
                            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                        }
                        if (!outputDone) outIndex = codec.dequeueOutputBuffer(info, 0)
                    }
                }
            } finally {
                runCatching { codec.stop() }
                runCatching { codec.release() }
                if (muxing) runCatching { muxer.stop() }
                runCatching { muxer.release() }
            }
            if (written == 0) throw IOException("AAC encoder produced nothing")
            val bytes = file.readBytes()
            if (bytes.size < 64) throw IOException("AAC file too small")
            return bytes
        } finally {
            file.delete()
        }
    }
}
