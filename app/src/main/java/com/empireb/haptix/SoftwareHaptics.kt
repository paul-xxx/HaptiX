package com.empireb.haptix

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * Plays a precomputed haptic envelope on the Vibrator, aligned to a playback position.
 * Fallback for devices whose audio HAL ignores haptic channels in audio streams.
 */
class SoftwareHaptics(context: Context) {

    private val vibrator: Vibrator? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            context.getSystemService(Vibrator::class.java)
        }

    private var running = false

    val available: Boolean get() = vibrator?.hasVibrator() == true

    fun start(envelope: ByteArray, positionMs: Int) {
        val v = vibrator ?: return
        stop()
        val step = HapticEnvelope.STEP_MS
        val from = (positionMs / step).coerceIn(0, envelope.size)
        if (from >= envelope.size) return

        // Merge equal neighbouring steps to keep the waveform short
        val timings = ArrayList<Long>()
        val amps = ArrayList<Int>()
        // First segment: remainder of the current step so we land on the grid
        var lastAmp = envelope[from].toInt() and 0xFF
        var lastLen = (step - positionMs % step).toLong()
        for (i in from + 1 until envelope.size) {
            val a = envelope[i].toInt() and 0xFF
            if (a == lastAmp) {
                lastLen += step
            } else {
                timings += lastLen; amps += lastAmp
                lastAmp = a; lastLen = step.toLong()
            }
        }
        timings += lastLen; amps += lastAmp
        if (amps.all { it == 0 }) return

        val effect = VibrationEffect.createWaveform(timings.toLongArray(), amps.toIntArray(), -1)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            v.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_MEDIA))
        } else {
            @Suppress("DEPRECATION")
            v.vibrate(
                effect,
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
        }
        running = true
    }

    fun stop() {
        if (running) {
            vibrator?.cancel()
            running = false
        }
    }

    companion object {
        /** True if the audio HAL can play haptic channels embedded in the audio stream. */
        fun isNativeSupported(): Boolean =
            // API 30 has no public check: assume no and use the software path
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && AudioManager.isHapticPlaybackSupported()
    }
}
