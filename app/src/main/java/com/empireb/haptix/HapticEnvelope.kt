package com.empireb.haptix

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Log
import java.io.File
import java.nio.ByteOrder
import kotlin.math.sqrt

/**
 * Decodes the haptic channel of a converted file into a vibration amplitude envelope
 * (one 0..255 value per [STEP_MS]). Used when the device audio HAL can't play
 * haptic channels itself, so we drive the Vibrator manually.
 */
object HapticEnvelope {
    const val STEP_MS = 20
    private const val TAG = "HaptiX"
    private const val TIMEOUT_US = 10_000L

    fun load(context: Context, file: HapticFile): ByteArray? {
        val key = (file.uri.toString() + "|" + file.size + "|" + file.dateModified).hashCode()
        val cache = File(context.cacheDir, "envelope_%08x.bin".format(key))
        if (cache.exists() && cache.length() > 0) return cache.readBytes()

        val envelope = try {
            decode(context, file)
        } catch (e: Exception) {
            Log.e(TAG, "Envelope decode failed for ${file.name}", e)
            null
        } ?: return null

        runCatching { cache.writeBytes(envelope) }
        return envelope
    }

    private fun decode(context: Context, file: HapticFile): ByteArray? {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(context, file.uri, null)
            val trackIndex = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return null
            extractor.selectTrack(trackIndex)
            val inputFormat = extractor.getTrackFormat(trackIndex)
            val mime = inputFormat.getString(MediaFormat.KEY_MIME)!!

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(inputFormat, null, null, 0)
            codec.start()

            var sampleRate = inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var pcmFloat = false
            var hapticChannel = pickHapticChannel(inputFormat, channels)

            val rms = ArrayList<Float>(16_384)
            var windowSum = 0.0
            var windowCount = 0
            var windowSize = sampleRate * STEP_MS / 1000
            var lp = 0f
            var lpAlpha = lowpassAlpha(sampleRate)

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false

            while (!outputDone) {
                if (!inputDone) {
                    val inIndex = codec.dequeueInputBuffer(TIMEOUT_US)
                    if (inIndex >= 0) {
                        val buf = codec.getInputBuffer(inIndex)!!
                        val size = extractor.readSampleData(buf, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                val outIndex = codec.dequeueOutputBuffer(info, TIMEOUT_US)
                when {
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val f = codec.outputFormat
                        sampleRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        pcmFloat = f.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                                f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                        hapticChannel = pickHapticChannel(f, channels)
                        windowSize = sampleRate * STEP_MS / 1000
                        lpAlpha = lowpassAlpha(sampleRate)
                    }
                    outIndex >= 0 -> {
                        val out = codec.getOutputBuffer(outIndex)!!.order(ByteOrder.nativeOrder())
                        out.position(info.offset)
                        out.limit(info.offset + info.size)
                        val bytesPerSample = if (pcmFloat) 4 else 2
                        val frames = info.size / (bytesPerSample * channels)
                        for (frame in 0 until frames) {
                            val base = info.offset + frame * channels * bytesPerSample
                            val s = if (hapticChannel >= 0) {
                                sample(out, base + hapticChannel * bytesPerSample, pcmFloat)
                            } else {
                                // No dedicated haptic channel: low-passed mono mix (~150 Hz)
                                var acc = 0f
                                for (c in 0 until channels) acc += sample(out, base + c * bytesPerSample, pcmFloat)
                                lp += lpAlpha * (acc / channels - lp)
                                lp
                            }
                            windowSum += s * s
                            if (++windowCount >= windowSize) {
                                rms += sqrt(windowSum / windowCount).toFloat()
                                windowSum = 0.0
                                windowCount = 0
                            }
                        }
                        codec.releaseOutputBuffer(outIndex, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    }
                }
            }

            Log.i(TAG, "Envelope: ${rms.size} steps, sr=$sampleRate ch=$channels hapticCh=$hapticChannel float=$pcmFloat")
            return normalize(rms)
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            extractor.release()
        }
    }

    /** Our converter writes L, R, Haptic: haptic channel is the last one. Plain stereo/mono: -1 (use low-passed mix). */
    @Suppress("UNUSED_PARAMETER")
    private fun pickHapticChannel(format: MediaFormat, channels: Int): Int =
        if (channels >= 3) channels - 1 else -1

    private fun lowpassAlpha(sampleRate: Int): Float {
        val rc = 1f / (2f * Math.PI.toFloat() * 150f)
        val dt = 1f / sampleRate
        return dt / (rc + dt)
    }

    private fun sample(buf: java.nio.ByteBuffer, pos: Int, isFloat: Boolean): Float =
        if (isFloat) buf.getFloat(pos) else buf.getShort(pos) / 32768f

    private fun normalize(rms: List<Float>): ByteArray {
        if (rms.isEmpty()) return ByteArray(0)
        // Normalize to the 98th percentile so a few peaks don't make everything weak
        val sorted = rms.sorted()
        val ref = sorted[((sorted.size - 1) * 0.98).toInt()].coerceAtLeast(1e-4f)
        return ByteArray(rms.size) { i ->
            val v = (rms[i] / ref).coerceIn(0f, 1f)
            val amp = (v * 255).toInt()
            (if (amp < 12) 0 else amp).toByte() // kill noise floor
        }
    }
}
