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
package com.rtbishop.look4sat.core.domain.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** Receiver modes. [cutoffHz] is the one-sided channel filter width before demodulation. */
enum class SdrMode(val label: String, val cutoffHz: Int) {
    FM("FM", 7_500),
    DATA("FM data", 14_000),
    AM("AM", 5_000),
    USB("USB", 3_000),
    LSB("LSB", 3_000),
    CW("CW", 2_000);

    companion object {
        /** Picks a receiver mode for a SatNOGS / Look4Sat downlink mode string. */
        fun fromSatMode(mode: String?): SdrMode {
            val m = mode?.uppercase()?.trim().orEmpty()
            return when {
                m.isEmpty() -> FM
                m.contains("AFSK") || m.contains("SSTV") -> FM
                m.contains("LSB") -> LSB
                m.contains("USB") || m.contains("SSB") || m.contains("PSK") -> USB
                m.contains("CW") || m.contains("MORSE") -> CW
                m.contains("FSK") || m.contains("MSK") || m.contains("G3RUH") || m.contains("APT") || m.contains("LORA") -> DATA
                m == "AM" -> AM
                else -> FM
            }
        }
    }
}

/**
 * The whole receive chain, pure Kotlin so it runs (and is tested) on the JVM:
 * 8-bit IQ at [INPUT_RATE] -> NCO to the channel -> /5 to [MID_RATE] (spectrum taken here, centred on the
 * channel) -> /4 to [AUDIO_RATE] with the mode's channel filter -> demodulator -> audio floats in -1..1.
 *
 * Not thread safe: [process] runs on one thread; the @Volatile settings may be changed from any thread and
 * take effect at the start of the next block.
 */
class SdrDsp {

    companion object {
        const val INPUT_RATE = 960_000
        const val MID_RATE = 192_000
        const val AUDIO_RATE = 48_000
        const val FFT_SIZE = 1024
        private const val DECIM1 = INPUT_RATE / MID_RATE
        private const val DECIM2 = MID_RATE / AUDIO_RATE
        private const val SPECTRUM_FPS = 15
        private const val SSB_SHIFT = 1500.0
        private const val CW_PITCH = 700.0
    }

    /** Channel frequency minus tuner centre frequency, Hz. Doppler steps only move this. */
    @Volatile var channelOffsetHz = 0.0
    @Volatile var mode = SdrMode.FM
    /** Squelch threshold in dBFS of the channel; at or below -120 it is open. FM / data only. */
    @Volatile var squelchDb = -120f
    @Volatile var volume = 0.8f

    /** Channel power in dBFS, for the S-meter. */
    @Volatile var signalDb = -120f
        private set

    /** Receives each new spectrum line: [FFT_SIZE] power values in dB, lowest frequency first, centred on the channel. */
    var onSpectrum: ((FloatArray) -> Unit)? = null

    private val stage1 = FirDecimator(lowpass(47, 60_000.0, INPUT_RATE.toDouble()), DECIM1)
    private var stage2 = FirDecimator(lowpass(95, mode.cutoffHz.toDouble(), MID_RATE.toDouble()), DECIM2)
    private var builtMode = mode
    private var ssbFilter = FirDecimator(lowpass(127, 1400.0, AUDIO_RATE.toDouble()), 1)
    private var cwFilter = FirDecimator(lowpass(255, 300.0, AUDIO_RATE.toDouble()), 1)

    // NCO as a rotating phasor, renormalised every block
    private var oscR = 1.0
    private var oscI = 0.0
    private var builtOffset = Double.NaN
    private var rotR = 1.0
    private var rotI = 0.0

    private var midI = FloatArray(0); private var midQ = FloatArray(0)
    private var chI = FloatArray(0); private var chQ = FloatArray(0)
    private var tmpI = FloatArray(0); private var tmpQ = FloatArray(0)

    private val fftRe = FloatArray(FFT_SIZE); private val fftIm = FloatArray(FFT_SIZE)
    private val ringI = FloatArray(FFT_SIZE); private val ringQ = FloatArray(FFT_SIZE)
    private var ringPos = 0
    private var sinceSpectrum = 0
    private val window = FloatArray(FFT_SIZE) { (0.5 - 0.5 * cos(2 * PI * it / (FFT_SIZE - 1))).toFloat() }

    // demodulator state
    private var prevI = 0f; private var prevQ = 0f
    private var deemph = 0f
    private var dcIn = 0f; private var dcOut = 0f
    private var agcPeak = 1e-3f
    private var auxPhase = 0.0
    private var powerAvg = 1e-12

    /**
     * Processes [length] bytes of interleaved unsigned 8-bit IQ (rtl_tcp format) from [iq] and returns the
     * number of audio samples written to [audio]. [audio] must hold at least length / 2 / 20 + 1 samples.
     */
    fun process(iq: ByteArray, length: Int, audio: FloatArray): Int {
        val n = length / 2
        if (n == 0) return 0
        rebuildIfNeeded()
        ensure(n)

        // 1. NCO + first decimation
        var oR = oscR; var oI = oscI
        val rR = rotR; val rI = rotI
        var m = 0
        var k = 0
        for (s in 0 until n) {
            val i = ((iq[k].toInt() and 0xff) - 127.5f) / 127.5f
            val q = ((iq[k + 1].toInt() and 0xff) - 127.5f) / 127.5f
            k += 2
            val mi = (i * oR - q * oI).toFloat()
            val mq = (i * oI + q * oR).toFloat()
            val nR = oR * rR - oI * rI
            oI = oR * rI + oI * rR
            oR = nR
            if (stage1.push(mi, mq)) {
                midI[m] = stage1.outI; midQ[m] = stage1.outQ; m++
            }
        }
        val mag = sqrt(oR * oR + oI * oI)
        oscR = oR / mag; oscI = oI / mag

        spectrum(midI, midQ, m)

        // 2. channel filter + second decimation
        var c = 0
        var power = 0.0
        for (s in 0 until m) {
            if (stage2.push(midI[s], midQ[s])) {
                val a = stage2.outI; val b = stage2.outQ
                chI[c] = a; chQ[c] = b; c++
                power += a * a + b * b
            }
        }
        if (c > 0) {
            powerAvg = 0.7 * powerAvg + 0.3 * (power / c)
            signalDb = (10 * log10(powerAvg + 1e-12)).toFloat()
        }

        // 3. demodulation
        val md = builtMode
        when (md) {
            SdrMode.FM, SdrMode.DATA -> demodFm(c, audio, md == SdrMode.FM)
            SdrMode.AM -> demodAm(c, audio)
            SdrMode.USB, SdrMode.LSB -> demodSsb(c, audio, md == SdrMode.USB)
            SdrMode.CW -> demodCw(c, audio)
        }
        val open = squelchDb <= -120f || signalDb > squelchDb || (md != SdrMode.FM && md != SdrMode.DATA)
        val v = if (open) volume else 0f
        for (s in 0 until c) audio[s] = (audio[s] * v).coerceIn(-1f, 1f)
        return c
    }

    private fun rebuildIfNeeded() {
        val md = mode
        if (md != builtMode) {
            stage2 = FirDecimator(lowpass(95, md.cutoffHz.toDouble(), MID_RATE.toDouble()), DECIM2)
            builtMode = md
            agcPeak = 1e-3f
        }
        val off = channelOffsetHz
        if (off != builtOffset) {
            val w = -2 * PI * off / INPUT_RATE
            rotR = cos(w); rotI = sin(w)
            builtOffset = off
        }
    }

    private fun ensure(n: Int) {
        val mid = n / DECIM1 + 2
        if (midI.size < mid) { midI = FloatArray(mid); midQ = FloatArray(mid) }
        val ch = mid / DECIM2 + 2
        if (chI.size < ch) { chI = FloatArray(ch); chQ = FloatArray(ch); tmpI = FloatArray(ch); tmpQ = FloatArray(ch) }
    }

    private fun demodFm(n: Int, out: FloatArray, voice: Boolean) {
        // deviation of 5 kHz -> full scale
        val scale = (AUDIO_RATE / (2 * PI * 5_000.0)).toFloat()
        val a = exp(-2 * PI * 3_000.0 / AUDIO_RATE).toFloat()
        var pI = prevI; var pQ = prevQ
        for (s in 0 until n) {
            val i = chI[s]; val q = chQ[s]
            val re = i * pI + q * pQ
            val im = q * pI - i * pQ
            var y = atan2(im, re) * scale
            pI = i; pQ = q
            if (voice) { deemph = a * deemph + (1 - a) * y; y = deemph * 1.5f }
            out[s] = dcBlock(y)
        }
        prevI = pI; prevQ = pQ
    }

    private fun demodAm(n: Int, out: FloatArray) {
        for (s in 0 until n) out[s] = dcBlock(hypot(chI[s], chQ[s]))
        agc(out, n)
    }

    private fun demodSsb(n: Int, out: FloatArray, upper: Boolean) {
        // move the 0..3 kHz (USB) or -3..0 kHz (LSB) sideband onto 0 Hz, filter +-1.4 kHz, move it back up and
        // take the real part
        val sign = if (upper) -1.0 else 1.0
        val w = 2 * PI * SSB_SHIFT / AUDIO_RATE
        var ph = auxPhase
        var t = 0
        for (s in 0 until n) {
            val c = cos(ph * sign).toFloat(); val sn = sin(ph * sign).toFloat()
            val i = chI[s] * c - chQ[s] * sn
            val q = chI[s] * sn + chQ[s] * c
            if (ssbFilter.push(i, q)) {
                val c2 = cos(-ph * sign).toFloat(); val s2 = sin(-ph * sign).toFloat()
                out[t++] = ssbFilter.outI * c2 - ssbFilter.outQ * s2
            }
            ph += w
            if (ph > 2 * PI) ph -= 2 * PI
        }
        auxPhase = ph
        agc(out, t)
    }

    private fun demodCw(n: Int, out: FloatArray) {
        val w = 2 * PI * CW_PITCH / AUDIO_RATE
        var ph = auxPhase
        var t = 0
        for (s in 0 until n) {
            if (cwFilter.push(chI[s], chQ[s])) {
                out[t++] = (cwFilter.outI * cos(ph) - cwFilter.outQ * sin(ph)).toFloat()
            }
            ph += w
            if (ph > 2 * PI) ph -= 2 * PI
        }
        auxPhase = ph
        agc(out, t)
    }

    private fun dcBlock(x: Float): Float {
        val y = x - dcIn + 0.995f * dcOut
        dcIn = x; dcOut = y
        return y
    }

    /** Fast attack, slow decay: keeps SSB / CW / AM at a steady level. */
    private fun agc(buf: FloatArray, n: Int) {
        var peak = agcPeak
        for (s in 0 until n) {
            val a = abs(buf[s])
            peak = if (a > peak) a else peak * 0.99995f
            peak = max(peak, 1e-5f)
            buf[s] = buf[s] * 0.5f / peak
        }
        agcPeak = peak
    }

    private fun spectrum(i: FloatArray, q: FloatArray, n: Int) {
        val cb = onSpectrum ?: return
        for (s in 0 until n) {
            ringI[ringPos] = i[s]; ringQ[ringPos] = q[s]
            ringPos = (ringPos + 1) % FFT_SIZE
        }
        sinceSpectrum += n
        if (sinceSpectrum < MID_RATE / SPECTRUM_FPS) return
        sinceSpectrum = 0
        for (s in 0 until FFT_SIZE) {
            val p = (ringPos + s) % FFT_SIZE
            fftRe[s] = ringI[p] * window[s]; fftIm[s] = ringQ[p] * window[s]
        }
        Fft.transform(fftRe, fftIm)
        val line = FloatArray(FFT_SIZE)
        val norm = 1f / (FFT_SIZE * FFT_SIZE)
        for (s in 0 until FFT_SIZE) {
            val b = (s + FFT_SIZE / 2) % FFT_SIZE // fftshift
            line[s] = (10 * log10((fftRe[b] * fftRe[b] + fftIm[b] * fftIm[b]) * norm + 1e-14f))
        }
        cb(line)
    }
}

/** Complex FIR filter with real taps that keeps every [decim]-th output. */
class FirDecimator(private val taps: FloatArray, private val decim: Int) {
    private val len = taps.size
    // doubled history so the inner loop never wraps
    private val histI = FloatArray(len * 2)
    private val histQ = FloatArray(len * 2)
    private var pos = 0
    private var phase = 0
    var outI = 0f; private set
    var outQ = 0f; private set

    /** Adds one sample; returns true when a new output is ready in [outI] / [outQ]. */
    fun push(i: Float, q: Float): Boolean {
        histI[pos] = i; histI[pos + len] = i
        histQ[pos] = q; histQ[pos + len] = q
        pos = if (pos + 1 == len) 0 else pos + 1
        phase++
        if (phase < decim) return false
        phase = 0
        var accI = 0f; var accQ = 0f
        var h = pos
        for (t in len - 1 downTo 0) {
            val c = taps[t]
            accI += histI[h] * c; accQ += histQ[h] * c
            h++
        }
        outI = accI; outQ = accQ
        return true
    }
}

/** Windowed-sinc (Blackman) low-pass with unity DC gain. */
fun lowpass(numTaps: Int, cutoffHz: Double, rate: Double): FloatArray {
    val fc = min(cutoffHz / rate, 0.499)
    val mid = (numTaps - 1) / 2.0
    val h = DoubleArray(numTaps) { n ->
        val x = n - mid
        val sinc = if (x == 0.0) 2 * fc else sin(2 * PI * fc * x) / (PI * x)
        val w = 0.42 - 0.5 * cos(2 * PI * n / (numTaps - 1)) + 0.08 * cos(4 * PI * n / (numTaps - 1))
        sinc * w
    }
    val sum = h.sum()
    return FloatArray(numTaps) { (h[it] / sum).toFloat() }
}

/** In-place iterative radix-2 FFT; the size must be a power of two. */
object Fft {
    fun transform(re: FloatArray, im: FloatArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) {
                var t = re[i]; re[i] = re[j]; re[j] = t
                t = im[i]; im[i] = im[j]; im[j] = t
            }
        }
        var size = 2
        while (size <= n) {
            val ang = -2 * PI / size
            val wR = cos(ang); val wI = sin(ang)
            var start = 0
            while (start < n) {
                var cR = 1.0; var cI = 0.0
                for (k in 0 until size / 2) {
                    val a = start + k; val b = a + size / 2
                    val tR = (re[b] * cR - im[b] * cI).toFloat()
                    val tI = (re[b] * cI + im[b] * cR).toFloat()
                    re[b] = re[a] - tR; im[b] = im[a] - tI
                    re[a] += tR; im[a] += tI
                    val nR = cR * wR - cI * wI
                    cI = cR * wI + cI * wR; cR = nR
                }
                start += size
            }
            size = size shl 1
        }
    }
}
