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
package com.rtbishop.look4sat.feature.radar

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.rtbishop.look4sat.core.domain.model.SatRadio
import com.rtbishop.look4sat.core.domain.repository.SdrState
import com.rtbishop.look4sat.core.domain.sdr.SdrMode
import com.rtbishop.look4sat.core.presentation.CardButton
import kotlinx.coroutines.flow.StateFlow
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.roundToLong

private const val WATERFALL_ROWS = 160
private val FINE_STEPS = listOf(-1000L to "-1k", -100L to "-100", 0L to "0", 100L to "+100", 1000L to "+1k")

@Composable
fun SdrPage(
    sdr: SdrState,
    radio: SatRadio?,
    isTracking: Boolean,
    spectrum: StateFlow<FloatArray>,
    spanHz: Int,
    onAction: (RadarAction) -> Unit
) {
    Column(
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(8.dp)
    ) {
        // Frequency and S-meter
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (sdr.channelHz > 0) "${formatSdrFrequency(sdr.channelHz)} MHz" else "--- MHz",
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.primary
                )
                val nominal = radio?.downlinkLow
                val doppler = if (nominal != null && sdr.channelHz > 0) sdr.channelHz - sdr.fineOffsetHz - nominal else null
                Text(
                    text = buildString {
                        append(sdr.mode.label)
                        if (doppler != null) append(String.format(Locale.ENGLISH, "  Doppler %+d Hz", doppler))
                        if (sdr.fineOffsetHz != 0L) append(String.format(Locale.ENGLISH, "  fine %+d Hz", sdr.fineOffsetHz))
                    },
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Column(horizontalAlignment = Alignment.End, modifier = Modifier.width(96.dp)) {
                Text(String.format(Locale.ENGLISH, "%.0f dBFS", sdr.signalDb), fontSize = 12.sp)
                LinearProgressIndicator(
                    progress = { ((sdr.signalDb + 100f) / 90f).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }

        Waterfall(
            spectrum = spectrum,
            spanHz = spanHz,
            onTap = { fraction ->
                // tap a signal to put the channel on it
                val delta = ((fraction - 0.5f) * spanHz).roundToLong()
                onAction(RadarAction.SdrSetFineOffset(((sdr.fineOffsetHz + delta) / 50) * 50))
            }
        )

        // Connection, tracking, recording
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            CardButton(
                onClick = { onAction(if (sdr.isConnected) RadarAction.DisconnectRadios else RadarAction.ConnectRadios) },
                text = when {
                    sdr.isConnecting -> "Connecting…"
                    sdr.isConnected -> "Disconnect"
                    else -> "Connect"
                },
                modifier = Modifier.weight(1f)
            )
            CardButton(
                onClick = { onAction(RadarAction.ToggleTracking) },
                text = if (isTracking) "Stop Doppler" else "Track Doppler",
                modifier = Modifier.weight(1f)
            )
            CardButton(
                onClick = { onAction(RadarAction.SdrToggleRecording) },
                text = if (sdr.isRecording) "● Stop rec" else "Record",
                modifier = Modifier.weight(1f)
            )
        }
        if (radio == null) {
            Text(
                "Pick a transceiver on the Transceivers page first: it sets the frequency and mode.",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        sdr.errorMessage?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 13.sp) }

        // Mode
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.fillMaxWidth()) {
            SdrMode.entries.forEach { mode ->
                FilterChip(
                    selected = sdr.mode == mode,
                    onClick = { onAction(RadarAction.SdrSetMode(mode)) },
                    label = { Text(mode.label, fontSize = 12.sp) }
                )
            }
        }

        // Fine tuning
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            FINE_STEPS.forEach { (step, label) ->
                CardButton(
                    onClick = { onAction(RadarAction.SdrSetFineOffset(if (step == 0L) 0L else sdr.fineOffsetHz + step)) },
                    text = label,
                    modifier = Modifier.weight(1f)
                )
            }
        }

        // Gain: slider position 0 = auto, then the tuner's gain steps
        val gains = SdrState.GAINS
        val gainIndex = if (sdr.gainTenthDb == SdrState.GAIN_AUTO) 0 else gains.indexOfFirst { it >= sdr.gainTenthDb }.coerceAtLeast(0) + 1
        LabeledSlider(
            label = if (gainIndex == 0) "Gain: auto" else String.format(Locale.ENGLISH, "Gain: %.1f dB", gains[gainIndex - 1] / 10f),
            value = gainIndex.toFloat(),
            range = 0f..gains.size.toFloat(),
            steps = gains.size - 1,
            onChange = { v ->
                val i = v.roundToInt()
                onAction(RadarAction.SdrSetGain(if (i == 0) SdrState.GAIN_AUTO else gains[i - 1]))
            }
        )
        LabeledSlider(
            label = "Volume: ${(sdr.volume * 100).roundToInt()} %",
            value = sdr.volume,
            range = 0f..1.5f,
            onChange = { onAction(RadarAction.SdrSetVolume(it)) }
        )
        LabeledSlider(
            label = if (sdr.squelchDb <= -120f) "Squelch: open" else String.format(Locale.ENGLISH, "Squelch: %.0f dBFS", sdr.squelchDb),
            value = sdr.squelchDb,
            range = -120f..-20f,
            onChange = { onAction(RadarAction.SdrSetSquelch(it)) }
        )

        // Hardware
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Text("Bias-T (LNA power)", modifier = Modifier.weight(1f), fontSize = 14.sp)
            Switch(checked = sdr.biasTee, onCheckedChange = { onAction(RadarAction.SdrSetBiasTee(it)) })
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("PPM: ${sdr.ppm}", modifier = Modifier.weight(1f), fontSize = 14.sp)
            CardButton(onClick = { onAction(RadarAction.SdrSetPpm(sdr.ppm - 1)) }, text = "-1", modifier = Modifier.width(56.dp))
            CardButton(onClick = { onAction(RadarAction.SdrSetPpm(sdr.ppm + 1)) }, text = "+1", modifier = Modifier.width(56.dp))
        }
        if (sdr.tunerHz > 0) {
            Text(
                "Tuner ${formatSdrFrequency(sdr.tunerHz)} MHz · waterfall ±${spanHz / 2000} kHz around the channel",
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun LabeledSlider(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    steps: Int = 0,
    onChange: (Float) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(label, fontSize = 13.sp)
        Slider(value = value.coerceIn(range), onValueChange = onChange, valueRange = range, steps = steps)
    }
}

/** Spectrum trace on top, scrolling waterfall below; the channel is always the centre line. */
@Composable
private fun Waterfall(spectrum: StateFlow<FloatArray>, spanHz: Int, onTap: (Float) -> Unit) {
    val line by spectrum.collectAsStateWithLifecycle()
    val waterfall = remember { WaterfallBuffer() }
    val frame = remember { mutableIntStateOf(0) }
    LaunchedEffect(line) {
        if (line.isNotEmpty()) { waterfall.add(line); frame.intValue++ }
    }
    val bitmap = remember(frame.intValue) { waterfall.bitmap() }
    val traceColor = MaterialTheme.colorScheme.primary
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color.Black)
            .pointerInput(spanHz) { detectTapGestures { onTap(it.x / size.width) } }
    ) {
        Canvas(modifier = Modifier.fillMaxWidth().height(56.dp)) {
            val l = line
            if (l.isEmpty()) return@Canvas
            val (lo, hi) = waterfall.range
            val path = Path()
            l.forEachIndexed { i, db ->
                val x = i * size.width / (l.size - 1)
                val y = size.height * (1f - ((db - lo) / (hi - lo)).coerceIn(0f, 1f))
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            drawPath(path, traceColor, style = Stroke(width = 1.5f))
            drawLine(Color.Red, Offset(size.width / 2, 0f), Offset(size.width / 2, size.height), 1.5f)
        }
        Box {
            if (bitmap != null) {
                Image(
                    bitmap = bitmap.asImageBitmap(),
                    contentDescription = null,
                    contentScale = ContentScale.FillBounds,
                    modifier = Modifier.fillMaxWidth().height(120.dp)
                )
            } else {
                Text(
                    "Connect the RTL-SDR to see the waterfall",
                    color = Color.Gray,
                    fontSize = 12.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().height(120.dp).padding(top = 48.dp)
                )
            }
            Canvas(modifier = Modifier.fillMaxWidth().height(120.dp)) {
                drawLine(Color.Red.copy(alpha = 0.6f), Offset(size.width / 2, 0f), Offset(size.width / 2, size.height), 1f)
            }
        }
    }
}

/** Ring of spectrum rows turned into a bitmap, newest row on top, with an auto-ranging colour scale. */
private class WaterfallBuffer {
    private var width = 0
    private var pixels = IntArray(0)
    private var head = 0
    private var rows = 0
    var range = -100f to -40f
        private set

    fun add(line: FloatArray) {
        if (line.size != width) {
            width = line.size; pixels = IntArray(width * WATERFALL_ROWS); head = 0; rows = 0
        }
        // noise floor ~ 20th percentile, 45 dB of range above it, smoothed
        val sorted = line.copyOf().also { it.sort() }
        val floor = sorted[sorted.size / 5]
        val lo = range.first * 0.9f + (floor - 5f) * 0.1f
        range = lo to lo + 45f
        head = (head - 1 + WATERFALL_ROWS) % WATERFALL_ROWS
        val base = head * width
        for (i in 0 until width) pixels[base + i] = colour((line[i] - range.first) / (range.second - range.first))
        if (rows < WATERFALL_ROWS) rows++
    }

    fun bitmap(): Bitmap? {
        if (rows == 0) return null
        val out = IntArray(width * WATERFALL_ROWS)
        for (r in 0 until WATERFALL_ROWS) {
            val src = ((head + r) % WATERFALL_ROWS) * width
            System.arraycopy(pixels, src, out, r * width, width)
        }
        return Bitmap.createBitmap(out, width, WATERFALL_ROWS, Bitmap.Config.ARGB_8888)
    }

    /** black -> blue -> cyan -> yellow -> red */
    private fun colour(v: Float): Int {
        val x = v.coerceIn(0f, 1f) * 4f
        val (r, g, b) = when {
            x < 1f -> Triple(0f, 0f, x)
            x < 2f -> Triple(0f, x - 1f, 1f)
            x < 3f -> Triple(x - 2f, 1f, 3f - x)
            else -> Triple(1f, 4f - x, 0f)
        }
        return (0xff shl 24) or ((r * 255).toInt() shl 16) or ((g * 255).toInt() shl 8) or (b * 255).toInt()
    }
}

private fun formatSdrFrequency(hz: Long): String =
    String.format(Locale.ENGLISH, "%d.%03d.%03d", hz / 1_000_000, (hz / 1_000) % 1_000, hz % 1_000)
