package com.netcam.pro.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.pow
import kotlin.math.roundToInt

fun copyToClipboard(ctx: Context, label: String, text: String) {
    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText(label, text))
    Toast.makeText(ctx, "$label copied", Toast.LENGTH_SHORT).show()
}

fun fmtShutter(ns: Long): String {
    if (ns <= 0) return "—"
    val s = ns / 1e9
    return if (s >= 0.5) "%.1fs".format(s) else "1/${(1.0 / s).roundToInt()}"
}

@Composable
fun SectionCard(title: String, subtitle: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = Surface1),
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, color = Accent)
            if (subtitle != null) Text(subtitle, fontSize = 12.sp, color = TextDim)
            content()
        }
    }
}

@Composable
fun StatusDot(color: Color, size: Int = 10) {
    Box(Modifier.size(size.dp).clip(CircleShape).background(color))
}

@Composable
fun StatusRow(label: String, value: String, color: Color = Color.Unspecified, ok: Boolean? = null) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        if (ok != null) { StatusDot(if (ok) Good else Bad); Spacer(Modifier.width(8.dp)) }
        Text(label, color = TextDim, fontSize = 13.sp, modifier = Modifier.weight(1f))
        Text(value, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = color, fontFamily = FontFamily.Default)
    }
}

@Composable
fun Pill(text: String, color: Color = Accent) {
    Surface(color = color.copy(alpha = 0.16f), shape = RoundedCornerShape(50)) {
        Text(text, color = color, fontSize = 11.sp, fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp))
    }
}

/** Slider with label, value read-out, and an inline reason when the hardware lacks the feature. */
@Composable
fun SliderRow(
    label: String, valueText: String, value: Float, range: ClosedFloatingPointRange<Float>,
    enabled: Boolean = true, reason: String? = null, steps: Int = 0, onFinished: (() -> Unit)? = null, onChange: (Float) -> Unit
) {
    Column(Modifier.alpha(if (enabled) 1f else 0.45f)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(label, fontSize = 13.sp, modifier = Modifier.weight(1f))
            Text(if (enabled) valueText else "n/a", fontSize = 13.sp, color = Accent, fontWeight = FontWeight.Medium)
        }
        Slider(
            value = value.coerceIn(range.start, range.endInclusive), onValueChange = onChange, valueRange = range,
            enabled = enabled, steps = steps, onValueChangeFinished = onFinished,
            modifier = Modifier.height(28.dp)
        )
        if (!enabled && reason != null) Text(reason, fontSize = 11.sp, color = Warn)
    }
}

@Composable
fun SwitchRow(label: String, checked: Boolean, enabled: Boolean = true, reason: String? = null, onChange: (Boolean) -> Unit) {
    Column(Modifier.alpha(if (enabled) 1f else 0.45f)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(label, fontSize = 13.sp, modifier = Modifier.weight(1f))
            Switch(checked = checked && enabled, onCheckedChange = onChange, enabled = enabled)
        }
        if (!enabled && reason != null) Text(reason, fontSize = 11.sp, color = Warn)
    }
}

/** Segmented single-choice selector; options can be individually disabled. */
@Composable
fun Segmented(options: List<String>, selected: Int, enabledFlags: List<Boolean>? = null, onSelect: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        options.forEachIndexed { i, o ->
            val en = enabledFlags?.getOrNull(i) ?: true
            val sel = i == selected
            Surface(
                onClick = { if (en) onSelect(i) },
                enabled = en,
                shape = RoundedCornerShape(10.dp),
                color = if (sel) Accent else Surface2,
                modifier = Modifier.weight(1f).alpha(if (en) 1f else 0.4f)
            ) {
                Text(o, fontSize = 12.sp, fontWeight = FontWeight.Medium,
                    color = if (sel) Color(0xFF00232B) else Color(0xFFE2E8F0),
                    modifier = Modifier.padding(vertical = 9.dp), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            }
        }
    }
}

@Composable
fun PrimaryButton(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, danger: Boolean = false, onClick: () -> Unit) {
    Button(
        onClick = onClick, enabled = enabled, modifier = modifier.height(46.dp), shape = RoundedCornerShape(12.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = if (danger) Bad else Accent,
            contentColor = Color(0xFF00232B)
        )
    ) { Text(text, fontWeight = FontWeight.SemiBold, fontSize = 14.sp) }
}

@Composable
fun GhostButton(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick, enabled = enabled, modifier = modifier.height(42.dp), shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        contentPadding = PaddingValues(horizontal = 10.dp)
    ) { Text(text, fontSize = 12.sp, color = Color(0xFFE2E8F0)) }
}

/** log-scale slider mapping helpers */
fun logValue(t: Float, min: Double, max: Double): Double = min * (max / min).pow(t.toDouble())
fun logFraction(v: Double, min: Double, max: Double): Float =
    (kotlin.math.ln(v / min) / kotlin.math.ln(max / min)).toFloat().coerceIn(0f, 1f)
