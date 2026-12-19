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
package com.rtbishop.look4sat.core.data.framework

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Environment
import android.util.Log
import android.net.Uri
import com.rtbishop.look4sat.core.domain.repository.ISdrReceiver
import com.rtbishop.look4sat.core.domain.repository.SdrState
import com.rtbishop.look4sat.core.domain.sdr.SdrDsp
import com.rtbishop.look4sat.core.domain.sdr.SdrMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * RTL-SDR over the rtl_tcp protocol. On the phone the server is the "SDR driver" app
 * (marto.rtl_tcp_andro), started here with its iqsrc:// intent; any rtl_tcp on the network works too
 * (address host:port in the radio settings).
 *
 * The tuner sits [TUNER_OFFSET] below the channel so its DC spike stays out of the passband, and it is only
 * retuned when the channel wanders outside [MIN_OFFSET]..[MAX_OFFSET]: Doppler steps move the software NCO
 * alone, so the audio never clicks while tracking.
 */
class RtlSdrReceiver(
    private val context: Context,
    private val scope: CoroutineScope,
    private val address: () -> String
) : ISdrReceiver {

    private companion object {
        const val TAG = "RtlSdr"
        const val TUNER_OFFSET = 120_000L
        const val MIN_OFFSET = 60_000L
        const val MAX_OFFSET = 360_000L
        const val DRIVER_PACKAGE = "marto.rtl_tcp_andro"
        const val CONNECT_TIMEOUT_MS = 15_000L
        const val CMD_FREQ = 0x01
        const val CMD_RATE = 0x02
        const val CMD_GAIN_MODE = 0x03
        const val CMD_GAIN = 0x04
        const val CMD_PPM = 0x05
        const val CMD_AGC = 0x08
        /** SDR driver extension: release the dongle and stop serving. */
        const val CMD_ANDROID_EXIT = 0x7e
    }

    private val prefs = context.getSharedPreferences("${context.packageName}_sdr", Context.MODE_PRIVATE)
    private val dsp = SdrDsp()
    private val _state = MutableStateFlow(
        SdrState(
            gainTenthDb = prefs.getInt("gain", SdrState.GAIN_AUTO),
            volume = prefs.getFloat("volume", 0.8f),
            squelchDb = prefs.getFloat("squelch", -120f),
            biasTee = prefs.getBoolean("biasTee", false),
            ppm = prefs.getInt("ppm", 0)
        )
    )
    override val state: StateFlow<SdrState> = _state
    private val _spectrum = MutableStateFlow(FloatArray(0))
    override val spectrum: StateFlow<FloatArray> = _spectrum
    override val spectrumSpanHz = SdrDsp.MID_RATE

    private val lock = Any()
    private var socket: Socket? = null
    private var output: OutputStream? = null
    private var readerJob: Job? = null
    private var audioTrack: AudioTrack? = null
    @Volatile private var targetHz = 0L
    @Volatile private var tunerHz = 0L
    @Volatile private var recorder: WavWriter? = null
    @Volatile private var closing = false

    init {
        dsp.volume = _state.value.volume
        dsp.squelchDb = _state.value.squelchDb
        dsp.onSpectrum = { _spectrum.value = it }
    }

    override val isConnected: Boolean get() = socket?.isConnected == true && readerJob?.isActive == true

    // ── IRadioController ─────────────────────────────────────────────────────

    override suspend fun connect(): Boolean = withContext(Dispatchers.IO) {
        if (isConnected) return@withContext true
        _state.update { it.copy(isConnecting = true, errorMessage = null) }
        val (host, port) = parseAddress(address())
        if (isLocal()) {
            if (!startDriver(port)) {
                _state.update { it.copy(isConnecting = false, errorMessage = "Install the \"SDR driver\" app ($DRIVER_PACKAGE) for RTL-SDR over USB") }
                return@withContext false
            }
        }
        val sock = openSocket(host, port)
        if (sock == null) {
            _state.update { it.copy(isConnecting = false, errorMessage = "No rtl_tcp at $host:$port (USB permission given? dongle plugged in?)") }
            return@withContext false
        }
        val input = sock.getInputStream()
        val header = ByteArray(12)
        if (!readFully(input, header) || String(header, 0, 4) != "RTL0") Log.w(TAG, "Unexpected rtl_tcp header")
        synchronized(lock) { socket = sock; output = sock.getOutputStream() }
        closing = false
        val s = _state.value
        send(CMD_RATE, SdrDsp.INPUT_RATE)
        send(CMD_PPM, s.ppm)
        send(CMD_AGC, 0)
        applyGain(s.gainTenthDb)
        tunerHz = 0L
        if (targetHz > 0) retune()
        startAudio()
        readerJob = scope.launch(Dispatchers.IO) { readLoop(input) }
        _state.update { it.copy(isConnected = true, isConnecting = false, errorMessage = null) }
        true
    }

    override suspend fun disconnect() {
        closing = true
        stopRecording()
        readerJob?.cancel()
        readerJob = null
        send(CMD_ANDROID_EXIT, 0)
        synchronized(lock) {
            runCatching { socket?.close() }
            socket = null; output = null
        }
        audioTrack?.let { runCatching { it.stop(); it.release() } }
        audioTrack = null
        _state.update { it.copy(isConnected = false, isConnecting = false) }
    }

    override suspend fun setFrequency(frequencyHz: Long): Boolean {
        targetHz = frequencyHz
        retune()
        return true
    }

    override suspend fun setMode(mode: String): Boolean {
        setSdrMode(SdrMode.fromSatMode(mode))
        return true
    }

    override suspend fun setCtcssMode(enabled: Boolean) = false
    override suspend fun setCtcssTone(toneHz: Double) = false

    /** Reports exactly what the tracker set, so it never mistakes the receiver for a hand-tuned radio. */
    override suspend fun readFrequencyAndMode(): Pair<Long, String> = targetHz to dsp.mode.label

    override suspend fun pttOn() = false
    override suspend fun pttOff() = false

    // ── ISdrReceiver ─────────────────────────────────────────────────────────

    override fun tune(frequencyHz: Long) {
        targetHz = frequencyHz
        retune()
    }

    override fun setFineOffset(offsetHz: Long) {
        _state.update { it.copy(fineOffsetHz = offsetHz) }
        retune()
    }

    override fun setSdrMode(mode: SdrMode) {
        dsp.mode = mode
        _state.update { it.copy(mode = mode) }
    }

    override fun setGain(tenthDb: Int) {
        prefs.edit().putInt("gain", tenthDb).apply()
        _state.update { it.copy(gainTenthDb = tenthDb) }
        scope.launch(Dispatchers.IO) { applyGain(tenthDb) }
    }

    override fun setVolume(volume: Float) {
        dsp.volume = volume
        prefs.edit().putFloat("volume", volume).apply()
        _state.update { it.copy(volume = volume) }
    }

    override fun setSquelch(db: Float) {
        dsp.squelchDb = db
        prefs.edit().putFloat("squelch", db).apply()
        _state.update { it.copy(squelchDb = db) }
    }

    override fun setBiasTee(enabled: Boolean) {
        prefs.edit().putBoolean("biasTee", enabled).apply()
        _state.update { it.copy(biasTee = enabled) }
        // The SDR driver only sets the bias-T when it opens the dongle (its -T argument), never over rtl_tcp:
        // restart it with the new setting.
        if (isConnected && isLocal()) {
            scope.launch {
                disconnect()
                delay(1_500)
                connect()
            }
        }
    }

    override fun setPpm(ppm: Int) {
        prefs.edit().putInt("ppm", ppm).apply()
        _state.update { it.copy(ppm = ppm) }
        scope.launch(Dispatchers.IO) { send(CMD_PPM, ppm) }
    }

    override fun startRecording(label: String) {
        if (recorder != null) return
        val dir = context.getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: context.filesDir
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val safe = label.replace(Regex("[^A-Za-z0-9_-]+"), "_").trim('_').ifEmpty { "sdr" }
        val file = File(dir, "${safe}_${stamp}_${_state.value.channelHz}Hz.wav")
        recorder = runCatching { WavWriter(file, SdrDsp.AUDIO_RATE) }.getOrNull()
        _state.update { it.copy(isRecording = recorder != null, recordingName = recorder?.let { file.absolutePath }) }
    }

    override fun stopRecording() {
        val r = recorder ?: return
        recorder = null
        runCatching { r.close() }
        _state.update { it.copy(isRecording = false) }
    }

    // ── internals ────────────────────────────────────────────────────────────

    private fun retune() {
        val target = targetHz
        if (target <= 0) return
        val channel = target + _state.value.fineOffsetHz
        var tuner = tunerHz
        val offset = channel - tuner
        if (tuner == 0L || offset < MIN_OFFSET || offset > MAX_OFFSET) {
            tuner = channel - TUNER_OFFSET
            tunerHz = tuner
            scope.launch(Dispatchers.IO) { send(CMD_FREQ, tuner.toInt()) }
        }
        dsp.channelOffsetHz = (channel - tuner).toDouble()
        _state.update { it.copy(channelHz = channel, tunerHz = tuner) }
    }

    private fun applyGain(tenthDb: Int) {
        if (tenthDb == SdrState.GAIN_AUTO) {
            send(CMD_GAIN_MODE, 0)
        } else {
            send(CMD_GAIN_MODE, 1)
            send(CMD_GAIN, tenthDb)
        }
    }

    private fun send(cmd: Int, value: Int) {
        val buf = ByteBuffer.allocate(5).order(ByteOrder.BIG_ENDIAN).put(cmd.toByte()).putInt(value).array()
        synchronized(lock) {
            val out = output ?: return
            runCatching { out.write(buf); out.flush() }.onFailure { Log.w(TAG, "send $cmd failed: $it") }
        }
    }

    private suspend fun readLoop(input: InputStream) {
        val buf = ByteArray(65_536)
        val audio = FloatArray(buf.size / 2 / 20 + 16)
        var carry = 0
        var lastMeter = 0L
        try {
            while (currentCoroutineContext().isActive) {
                val n = input.read(buf, carry, buf.size - carry)
                if (n < 0) break
                val total = carry + n
                val even = total and 1.inv()
                val count = dsp.process(buf, even, audio)
                carry = total - even
                if (carry == 1) buf[0] = buf[even]
                if (count > 0) {
                    audioTrack?.write(audio, 0, count, AudioTrack.WRITE_NON_BLOCKING)
                    recorder?.write(audio, count)
                }
                val now = System.currentTimeMillis()
                if (now - lastMeter > 200) {
                    lastMeter = now
                    _state.update { it.copy(signalDb = dsp.signalDb) }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "rtl_tcp stream ended: $e")
        }
        if (!closing) {
            _state.update { it.copy(errorMessage = "RTL-SDR connection lost") }
            disconnect()
        }
    }

    private fun startAudio() {
        val minBuf = AudioTrack.getMinBufferSize(SdrDsp.AUDIO_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT)
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
            )
            .setAudioFormat(
                AudioFormat.Builder().setSampleRate(SdrDsp.AUDIO_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT).build()
            )
            // ~0.5 s of slack absorbs the drift between the dongle's clock and the phone's audio clock
            .setBufferSizeInBytes(maxOf(minBuf * 4, SdrDsp.AUDIO_RATE * 4 / 2))
            .build()
        track.play()
        audioTrack = track
    }

    private fun startDriver(port: Int): Boolean {
        val freq = (targetHz.takeIf { it > 0 } ?: 437_000_000L) - TUNER_OFFSET
        val bias = if (_state.value.biasTee) 1 else 0
        val uri = Uri.parse("iqsrc://-a 127.0.0.1 -p $port -n 1 -s ${SdrDsp.INPUT_RATE} -f $freq -T $bias")
        val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(intent); true
        } catch (_: ActivityNotFoundException) {
            runCatching {
                context.startActivity(
                    Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$DRIVER_PACKAGE"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
            false
        }
    }

    /** The driver needs a moment (and the user's USB permission) before it listens: keep trying. */
    private suspend fun openSocket(host: String, port: Int): Socket? {
        val deadline = System.currentTimeMillis() + CONNECT_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            val s = Socket()
            try {
                s.connect(InetSocketAddress(host, port), 1000)
                s.tcpNoDelay = true
                s.receiveBufferSize = 1 shl 20
                return s
            } catch (_: Exception) {
                runCatching { s.close() }
                delay(500)
            }
        }
        return null
    }

    private fun readFully(input: InputStream, buf: ByteArray): Boolean {
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n < 0) return false
            off += n
        }
        return true
    }

    private fun isLocal(): Boolean = parseAddress(address()).first.let { it == "127.0.0.1" || it == "localhost" }

    private fun parseAddress(value: String): Pair<String, Int> {
        val v = value.trim().ifEmpty { "127.0.0.1:1234" }
        val host = v.substringBeforeLast(':', v).ifEmpty { "127.0.0.1" }
        val port = v.substringAfterLast(':', "").toIntOrNull() ?: 1234
        return host to port
    }
}

/** Minimal 16-bit PCM WAV writer; the header sizes are filled in on [close]. */
internal class WavWriter(file: File, private val rate: Int) {
    private val raf = RandomAccessFile(file, "rw").apply { setLength(0); write(ByteArray(44)) }
    private val pcm = ByteBuffer.allocate(4096 * 2).order(ByteOrder.LITTLE_ENDIAN)
    private var bytes = 0L

    fun write(samples: FloatArray, count: Int) {
        var i = 0
        while (i < count) {
            pcm.clear()
            val end = minOf(count, i + 4096)
            while (i < end) { pcm.putShort((samples[i].coerceIn(-1f, 1f) * 32767).toInt().toShort()); i++ }
            raf.write(pcm.array(), 0, pcm.position())
            bytes += pcm.position()
        }
    }

    fun close() {
        val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()).putInt((36 + bytes).toInt()).put("WAVE".toByteArray())
        h.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
        h.put("data".toByteArray()).putInt(bytes.toInt())
        raf.seek(0); raf.write(h.array()); raf.close()
    }
}
