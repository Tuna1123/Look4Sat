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
package com.rtbishop.look4sat.core.domain

import com.rtbishop.look4sat.core.domain.sdr.SdrDsp
import com.rtbishop.look4sat.core.domain.sdr.SdrMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

class SdrDspTest {

    private val offset = 150_000.0

    /** 8-bit IQ of a carrier at [carrierHz] from the tuner centre, frequency-modulated by [fm]. */
    private fun iq(seconds: Double, carrierHz: Double, fm: (Double) -> Double = { 0.0 }): ByteArray {
        val fs = SdrDsp.INPUT_RATE
        val n = (seconds * fs).toInt()
        val out = ByteArray(n * 2)
        val rnd = Random(1)
        var ph = 0.0
        for (k in 0 until n) {
            ph += 2 * PI * (carrierHz + fm(k.toDouble() / fs)) / fs
            out[2 * k] = (127.5 + 38 * cos(ph) + 2.5 * rnd.nextGaussian()).roundToInt().coerceIn(0, 255).toByte()
            out[2 * k + 1] = (127.5 + 38 * sin(ph) + 2.5 * rnd.nextGaussian()).roundToInt().coerceIn(0, 255).toByte()
        }
        return out
    }

    private fun demod(dsp: SdrDsp, iq: ByteArray): FloatArray {
        val all = ArrayList<Float>()
        val audio = FloatArray(4096)
        var p = 0
        while (p < iq.size) {
            val len = min(32_768, iq.size - p)
            val n = dsp.process(iq.copyOfRange(p, p + len), len, audio)
            for (i in 0 until n) all.add(audio[i])
            p += len
        }
        return all.drop(SdrDsp.AUDIO_RATE / 5).toFloatArray() // filters and AGC settle
    }

    private fun tone(x: FloatArray, hz: Double): Double {
        val w = 2 * PI * hz / SdrDsp.AUDIO_RATE
        val c = 2 * cos(w)
        var s1 = 0.0; var s2 = 0.0
        for (v in x) { val s = v + c * s1 - s2; s2 = s1; s1 = s }
        return sqrt(s1 * s1 + s2 * s2 - c * s1 * s2) / x.size
    }

    private fun dsp(mode: SdrMode) = SdrDsp().apply { channelOffsetHz = offset; this.mode = mode }

    @Test
    fun `FM recovers a 1 kHz tone 2 kHz off the nominal channel`() {
        val audio = demod(dsp(SdrMode.FM), iq(0.6, offset + 2_000, { 3_000 * sin(2 * PI * 1_000 * it) }))
        assertTrue(tone(audio, 1_000.0) > 20 * tone(audio, 2_300.0))
    }

    @Test
    fun `a carrier 40 kHz away stays out of the channel`() {
        val d = dsp(SdrMode.FM)
        demod(d, iq(0.4, offset + 40_000))
        val on = dsp(SdrMode.FM)
        demod(on, iq(0.4, offset))
        assertTrue("off ${d.signalDb} on ${on.signalDb}", on.signalDb - d.signalDb > 25)
    }

    @Test
    fun `CW carrier on the channel plays at 700 Hz`() {
        val audio = demod(dsp(SdrMode.CW), iq(0.6, offset))
        assertTrue(tone(audio, 700.0) > 20 * tone(audio, 1_500.0))
    }

    @Test
    fun `USB hears a tone above the carrier and LSB does not`() {
        val usb = demod(dsp(SdrMode.USB), iq(0.6, offset + 1_000))
        val lsb = demod(dsp(SdrMode.LSB), iq(0.6, offset + 1_000))
        assertTrue(tone(usb, 1_000.0) > 10 * tone(lsb, 1_000.0))
    }

    @Test
    fun `spectrum is centred on the channel`() {
        var line: FloatArray? = null
        val d = dsp(SdrMode.FM).apply { onSpectrum = { line = it } }
        demod(d, iq(0.3, offset + 5_000))
        val l = line!!
        val peak = l.indices.maxBy { l[it] }
        val binHz = SdrDsp.MID_RATE.toDouble() / SdrDsp.FFT_SIZE
        assertTrue(abs(peak - (SdrDsp.FFT_SIZE / 2 + (5_000 / binHz).roundToInt())) <= 1)
    }

    @Test
    fun `moving the NCO follows a Doppler-shifted carrier`() {
        val d = SdrDsp().apply { mode = SdrMode.CW }
        val fs = SdrDsp.INPUT_RATE
        val audio = FloatArray(4096)
        val tail = ArrayList<Float>()
        val rnd = Random(2)
        var ph = 0.0
        for (block in 0 until 60) { // 2 s, carrier sweeping 10 kHz/s, retuned 30 times a second
            val f = offset + 10_000.0 * block / 30
            val buf = ByteArray(fs / 30 * 2)
            for (k in 0 until fs / 30) {
                ph += 2 * PI * f / fs
                buf[2 * k] = (127.5 + 38 * cos(ph) + 2 * rnd.nextGaussian()).roundToInt().coerceIn(0, 255).toByte()
                buf[2 * k + 1] = (127.5 + 38 * sin(ph) + 2 * rnd.nextGaussian()).roundToInt().coerceIn(0, 255).toByte()
            }
            d.channelOffsetHz = f
            val n = d.process(buf, buf.size, audio)
            if (block >= 30) for (i in 0 until n) tail.add(audio[i])
        }
        val a = tail.toFloatArray()
        assertTrue(tone(a, 700.0) > 10 * tone(a, 1_200.0))
    }

    @Test
    fun `SatNOGS modes map to receiver modes`() {
        assertEquals(SdrMode.FM, SdrMode.fromSatMode("FM"))
        assertEquals(SdrMode.FM, SdrMode.fromSatMode("AFSK"))
        assertEquals(SdrMode.DATA, SdrMode.fromSatMode("GFSK"))
        assertEquals(SdrMode.DATA, SdrMode.fromSatMode("GMSK"))
        assertEquals(SdrMode.DATA, SdrMode.fromSatMode("FSK"))
        assertEquals(SdrMode.CW, SdrMode.fromSatMode("CW"))
        assertEquals(SdrMode.USB, SdrMode.fromSatMode("BPSK"))
        assertEquals(SdrMode.USB, SdrMode.fromSatMode("USB"))
        assertEquals(SdrMode.LSB, SdrMode.fromSatMode("LSB"))
        assertEquals(SdrMode.FM, SdrMode.fromSatMode(null))
    }
}
