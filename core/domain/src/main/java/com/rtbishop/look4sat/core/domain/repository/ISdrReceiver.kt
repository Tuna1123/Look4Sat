/*
 * Look4Sat. Amateur radio satellite tracker and pass predictor.
 * Copyright (C) 2019-2026 Arty Bishop and contributors.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package com.rtbishop.look4sat.core.domain.repository

import com.rtbishop.look4sat.core.domain.sdr.SdrMode
import kotlinx.coroutines.flow.StateFlow

data class SdrState(
    val isConnected: Boolean = false,
    val isConnecting: Boolean = false,
    /** Frequency the demodulator listens on, Doppler and fine offset included. */
    val channelHz: Long = 0L,
    /** Frequency the RTL-SDR tuner is set to. */
    val tunerHz: Long = 0L,
    val fineOffsetHz: Long = 0L,
    val mode: SdrMode = SdrMode.FM,
    /** Tuner gain in tenths of dB, or [GAIN_AUTO]. */
    val gainTenthDb: Int = GAIN_AUTO,
    val volume: Float = 0.8f,
    val squelchDb: Float = -120f,
    val biasTee: Boolean = false,
    val ppm: Int = 0,
    val signalDb: Float = -120f,
    val isRecording: Boolean = false,
    val recordingName: String? = null,
    val errorMessage: String? = null
) {
    companion object {
        const val GAIN_AUTO = -1
        /** R820T / R828D gain steps, tenths of dB. */
        val GAINS = listOf(0, 9, 14, 27, 37, 77, 87, 125, 144, 157, 166, 197, 207, 229, 254, 280, 297, 328, 338, 364, 372, 386, 402, 421, 434, 439, 445, 480, 496)
    }
}

/**
 * An RTL-SDR receiver. As an [IRadioController] it is the RX radio of the Doppler tracking service; on top of that
 * it demodulates and plays the audio itself and publishes a spectrum for the waterfall.
 */
interface ISdrReceiver : IRadioController {
    val state: StateFlow<SdrState>

    /** Latest spectrum line, dB, [spectrumSpanHz] wide and centred on [SdrState.channelHz]. */
    val spectrum: StateFlow<FloatArray>
    val spectrumSpanHz: Int

    /** Listen on a frequency without tracking (Doppler tracking overrides it while it runs). */
    fun tune(frequencyHz: Long)
    fun setFineOffset(offsetHz: Long)
    fun setSdrMode(mode: SdrMode)
    fun setGain(tenthDb: Int)
    fun setVolume(volume: Float)
    fun setSquelch(db: Float)
    fun setBiasTee(enabled: Boolean)
    fun setPpm(ppm: Int)

    /** Records the demodulated audio to a WAV file (48 kHz mono) in the app's Music folder. */
    fun startRecording(label: String)
    fun stopRecording()
}
