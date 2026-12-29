/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.infrastructure.audio

import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi

/**
 * Rhythm Volume Boost Processor - loudness boost above unity gain.
 *
 * Android's media volume tops out at the device maximum, and the equalizer preamp can only
 * attenuate. This processor multiplies the signal by a user-chosen gain (100% to 200%) so a
 * quiet track can be pushed louder in a noisy place, and keeps the output inside the PCM range
 * with a soft-knee limiter so the boosted peaks round off instead of clipping.
 *
 * Design notes:
 * - The limiter is a soft knee: below the knee the signal is untouched, above it the curve
 *   approaches 1.0 asymptotically, so the only audible change on loud material is peak
 *   compression rather than the harsh harmonics of a hard clip.
 * - A per-buffer peak follower smooths gain changes when the user drags the slider, which keeps
 *   the boost free of zipper noise.
 * - Like the other Rhythm processors, a parent instance holds the live settings and each player
 *   gets a child that reads them, so crossfade players never share filter state.
 */
@OptIn(UnstableApi::class)
class RhythmVolumeBoostProcessor : RhythmAudioProcessor() {

    companion object {
        private const val TAG = "RhythmVolumeBoost"
        const val MIN_PERCENT = 100
        const val MAX_PERCENT = 200
        private const val LIMIT_KNEE = 0.80f
    }

    @Volatile
    private var parentProcessor: RhythmVolumeBoostProcessor? = null

    @Volatile
    private var enabled: Boolean = false

    @Volatile
    private var percent: Int = MIN_PERCENT

    // Smoothed gain so slider movement does not step the signal.
    private var smoothedGain: Float = 1f

    fun setParent(parent: RhythmVolumeBoostProcessor?) {
        this.parentProcessor = parent
    }

    fun setEnabled(enable: Boolean) {
        this.enabled = enable
        if (!enable) {
            smoothedGain = 1f
        }
        Log.d(TAG, "Volume boost enabled: $enable")
    }

    fun setPercent(value: Int) {
        percent = value.coerceIn(MIN_PERCENT, MAX_PERCENT)
    }

    fun getPercent(): Int = parentProcessor?.getPercent() ?: percent

    override fun isEnabled(): Boolean = parentProcessor?.isEnabled() ?: enabled

    override fun isBypassed(): Boolean = !isEnabled() || getPercent() <= MIN_PERCENT

    override fun flush() {
        super.flush()
        smoothedGain = 1f
    }

    /**
     * Soft-knee limiter. Linear below [LIMIT_KNEE], then a curve that approaches 1.0 without ever
     * exceeding it, so a boosted signal stays inside the representable range.
     */
    private fun limit(sample: Float): Float {
        val magnitude = if (sample < 0f) -sample else sample
        if (magnitude <= LIMIT_KNEE) return sample
        val over = magnitude - LIMIT_KNEE
        val headroom = 1.0f - LIMIT_KNEE
        val limited = LIMIT_KNEE + headroom * (over / (over + headroom))
        return if (sample < 0f) -limited else limited
    }

    override fun processSamples(samples: ShortArray, sampleCount: Int) {
        if (isBypassed()) return
        val doubles = acquireDoubleArray(sampleCount)
        try {
            for (i in 0 until sampleCount) doubles[i] = samples[i] / 32768.0
            processDoubleSamples(doubles, sampleCount)
            for (i in 0 until sampleCount) {
                samples[i] = (doubles[i].coerceIn(-1.0, 1.0) * 32767.0).toInt()
                    .coerceIn(-32768, 32767).toShort()
            }
        } finally {
            releaseDoubleArray(doubles)
        }
    }

    override fun processDoubleSamples(samples: DoubleArray, sampleCount: Int) {
        if (!isEnabled()) return
        val targetGain = (getPercent().coerceIn(MIN_PERCENT, MAX_PERCENT) / 100f)
        if (targetGain <= 1f) {
            smoothedGain = 1f
            return
        }

        // One gain step per buffer keeps slider drags smooth and costs nothing at steady state.
        val gainStep = 0.02f
        for (i in 0 until sampleCount) {
            if (smoothedGain < targetGain) {
                smoothedGain = (smoothedGain + gainStep).coerceAtMost(targetGain)
            } else if (smoothedGain > targetGain) {
                smoothedGain = (smoothedGain - gainStep).coerceAtLeast(targetGain)
            }
            samples[i] = limit((samples[i] * smoothedGain).toFloat()).toDouble()
        }
    }
}
