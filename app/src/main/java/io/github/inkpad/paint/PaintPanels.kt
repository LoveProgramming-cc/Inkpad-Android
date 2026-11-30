@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package io.github.inkpad.paint

import androidx.compose.ui.graphics.graphicsLayer
import kotlin.math.exp
import kotlin.math.ln
import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush as GBrush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.inkpad.core.ByteSource
import io.github.inkpad.core.ImageData
import io.github.inkpad.core.paint.Blend
import io.github.inkpad.core.paint.Brush
import io.github.inkpad.core.paint.Colors
import io.github.inkpad.core.paint.Filters
import io.github.inkpad.core.paint.Layer
import io.github.inkpad.core.paint.Ruler
import io.github.inkpad.core.paint.Selection
import io.github.inkpad.core.paint.Symmetry
import io.github.inkpad.core.paint.Tile
import io.github.inkpad.core.paint.thumbnail
import io.github.inkpad.core.tr
import io.github.inkpad.core.trf
import io.github.inkpad.ui.DropDown
import io.github.inkpad.ui.Field
import io.github.inkpad.ui.Label
import io.github.inkpad.ui.Linked
import io.github.inkpad.ui.PillButton
import io.github.inkpad.ui.Switch
import io.github.inkpad.ui.palette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** Premultiplied ARGB pixels as a bitmap (the R and B swapped into the order Android keeps). */
fun bitmapOf(px: IntArray, w: Int, h: Int): Bitmap {
    val swz = IntArray(px.size)
    for (i in px.indices) { val c = px[i]; swz[i] = (c and 0xFF00FF00.toInt()) or ((c shr 16) and 0xFF) or ((c and 0xFF) shl 16) }
    return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { it.copyPixelsFromBuffer(java.nio.IntBuffer.wrap(swz)) }
}

/** A colour from hue (0..1, around the wheel), saturation and value. */
fun hsvColor(h: Double, s: Double, v: Double) = Colors.fromHsv(h * 360, s, v)

fun colorOf(c: DoubleArray) = Color(c[0].toFloat().coerceIn(0f, 1f), c[1].toFloat().coerceIn(0f, 1f), c[2].toFloat().coerceIn(0f, 1f))

@Composable
private fun Title(text: String) = Label(text, 16f, FontWeight.SemiBold)

@Composable
private fun Sub(text: String) = Label(text, 12f, FontWeight.SemiBold, color = palette.ink(0.5f), modifier = Modifier.padding(top = 4.dp))

@Composable
internal fun SliderRow(label: String, value: Double, low: Double, high: Double, shown: String, onChange: (Double) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Label(label, 13f, modifier = Modifier.width(96.dp), maxLines = 1)
        Box(Modifier.weight(1f)) { MiniSlider(value, low, high, null, onChange) }
        Label(shown, 12f, color = palette.ink(0.6f), modifier = Modifier.width(46.dp).padding(start = 6.dp), maxLines = 1)
    }
}

@Composable
private fun SwitchRow(label: String, on: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Label(label, 14f, modifier = Modifier.weight(1f))
        Switch(on, onChange)
    }
}

private fun pct(v: Double) = "${(v * 100).toInt()}%"

// -- brushes ------------------------------------------------------------------------------------

@Composable
fun ColumnScope.BrushPanel(ui: PaintUi) {
    val p = palette
    ui.brushTick
    val t = if (ui.isBrushTool) ui.tool else "paint"
    Row(verticalAlignment = Alignment.CenterVertically) {
        Title(when (t) { "erase" -> tr("橡皮擦"); "smudge" -> tr("涂抹工具"); "blur" -> tr("模糊工具"); else -> tr("笔刷") })
        Spacer(Modifier.weight(1f))
        SmallButton(tr("恢复默认")) { ui.resetBrush() }
    }
    // The presets, each with a stroke of itself.
    val kind = Brush.kindOf(t)
    val list = ui.brushes.filter { it.kind == kind }
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        for (b in list) {
            val chosen = ui.brushId(t) == b.id
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(9.dp)).background(if (chosen) p.accent.copy(alpha = 0.14f) else Color.Transparent)
                    .clickable { ui.chooseBrush(b.id, t) }.padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Label(b.label, 14f, if (chosen) FontWeight.SemiBold else FontWeight.Normal, modifier = Modifier.width(112.dp), maxLines = 1)
                BrushStroke(b, Modifier.weight(1f).height(34.dp))
            }
        }
    }
    val b = ui.brush(t)
    if (t == "erase" && ui.brushId(t) == Brush.STROKE_ERASER) {
        // The stroke eraser has nothing to set but its size: it takes whole strokes.
        Label(tr("碰到哪一笔就整笔擦掉，适合擦辅助线。只擦这次打开后、在当前图层画的笔画。"), 13f, color = p.ink(0.65f), maxLines = 3)
        Box(Modifier.fillMaxWidth().height(1.dp).background(p.ink(0.1f)))
        SliderRow(tr("大小"), b.size, 2.0, 80.0, "${b.size.toInt()}") { v -> ui.changeBrush { it.copy(size = v) } }
        return
    }
    Box(Modifier.fillMaxWidth().height(1.dp).background(p.ink(0.1f)))
    // What is set often, then the rest folded away under "Advanced".
    SliderRow(tr("大小"), ln(b.size) / ln(1000.0), 0.0, 1.0, "${b.size.toInt()} px") { f -> ui.setSize(Math.round(exp(f * ln(1000.0))).toDouble().coerceIn(1.0, 1000.0)) }
    SliderRow(tr("不透明度"), b.opacity, 0.01, 1.0, pct(b.opacity)) { v -> ui.changeBrush { it.copy(opacity = v) } }
    SliderRow(tr("硬度"), b.hardness, 0.0, 1.0, pct(b.hardness)) { v -> ui.changeBrush { it.copy(hardness = v) } }
    SliderRow(tr("流量"), b.flow, 0.01, 1.0, pct(b.flow)) { v -> ui.changeBrush { it.copy(flow = v) } }
    var more by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(9.dp)).clickable { more = !more }.padding(vertical = 6.dp, horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Label(tr("高级设置"), 14f, FontWeight.SemiBold, modifier = Modifier.weight(1f))
        io.github.inkpad.ui.Icon("chevron", size = 16.dp, modifier = Modifier.graphicsLayer { rotationZ = if (more) 180f else 0f })
    }
    if (more) {
        Sub(tr("笔触"))
        SliderRow(tr("防抖"), b.stabilizer, 0.0, 1.0, pct(b.stabilizer)) { v -> ui.changeBrush { it.copy(stabilizer = v) } }
        SliderRow(tr("笔锋"), b.taper, 0.0, 1.0, pct(b.taper)) { v -> ui.changeBrush { it.copy(taper = v) } }
        SliderRow(tr("间距"), b.spacing, 0.02, 1.0, pct(b.spacing)) { v -> ui.changeBrush { it.copy(spacing = v) } }
        SliderRow(tr("最小大小"), b.minSize, 0.0, 1.0, pct(b.minSize)) { v -> ui.changeBrush { it.copy(minSize = v) } }
        SliderRow(tr("散布"), b.scatter, 0.0, 2.0, pct(b.scatter)) { v -> ui.changeBrush { it.copy(scatter = v) } }
        Sub(tr("笔尖形状"))
        SliderRow(tr("圆度"), b.roundness, 0.1, 1.0, pct(b.roundness)) { v -> ui.changeBrush { it.copy(roundness = v) } }
        SliderRow(tr("角度"), b.angle, 0.0, 180.0, "${b.angle.toInt()}°") { v -> ui.changeBrush { it.copy(angle = v) } }
        SwitchRow(tr("跟随笔画方向"), b.followAngle) { v -> ui.changeBrush { it.copy(followAngle = v) } }
        Sub(tr("压感与倾斜"))
        SliderRow(tr("压力→大小"), b.sizePressure, 0.0, 1.0, pct(b.sizePressure)) { v -> ui.changeBrush { it.copy(sizePressure = v) } }
        SliderRow(tr("压力→透明"), b.opacityPressure, 0.0, 1.0, pct(b.opacityPressure)) { v -> ui.changeBrush { it.copy(opacityPressure = v) } }
        SliderRow(tr("倾斜→笔形"), b.tilt, 0.0, 1.0, pct(b.tilt)) { v -> ui.changeBrush { it.copy(tilt = v) } }
        Sub(tr("质感"))
        SliderRow(tr("纹理"), b.grain, 0.0, 1.0, pct(b.grain)) { v -> ui.changeBrush { it.copy(grain = v) } }
        if (b.kind == "paint") {
            SliderRow(tr("混色"), b.mixing, 0.0, 1.0, pct(b.mixing)) { v -> ui.changeBrush { it.copy(mixing = v) } }
            SliderRow(tr("湿边"), b.wetEdge, 0.0, 1.0, pct(b.wetEdge)) { v -> ui.changeBrush { it.copy(wetEdge = v) } }
        }
        SwitchRow(tr("叠加（不封顶）"), b.buildup) { v -> ui.changeBrush { it.copy(buildup = v) } }
    }
}

/** A short S painted with the brush itself (by the same engine as the canvas), to tell the presets apart. */
@Composable
private fun BrushStroke(b: Brush, modifier: Modifier) {
    val ink = palette.ink
    val dark = palette.dark
    var img by remember(b, dark) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(b, dark) {
        img = withContext(Dispatchers.Default) { brushPreview(b, if (dark) doubleArrayOf(1.0, 1.0, 1.0) else doubleArrayOf(0.12, 0.12, 0.14)) }
    }
    Box(modifier) {
        img?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = androidx.compose.ui.layout.ContentScale.Fit) }
    }
    @Suppress("UNUSED_EXPRESSION") ink
}

private val previews = HashMap<String, ImageBitmap>()

private fun brushPreview(b: Brush, color: DoubleArray): ImageBitmap {
    val key = b.toJson().toString() + color.toList()
    previews[key]?.let { return it }
    val w = 360; val h = 64
    val surface = io.github.inkpad.core.paint.Surface(w, h, emptyMap())
    if (b.id == Brush.STROKE_ERASER) {
        // Two crossing strokes, one of them taken away whole (left as a faint trace).
        val pen = Brush("line", "", size = 4.0, hardness = 1.0, spacing = 0.05, sizePressure = 0.0)
        for ((k, alpha) in listOf(0 to 1.0, 1 to 0.18)) {
            val c = doubleArrayOf(color[0], color[1], color[2])
            val bp = io.github.inkpad.core.paint.Painter(surface, surface.commit(), pen.copy(opacity = alpha), c, null, null, false)
            for (i in 0..60) {
                val tt = i / 60.0
                val x = w * (0.05 + 0.9 * tt)
                val y = h / 2 + (if (k == 0) 1 else -1) * sin(tt * Math.PI * 2) * h * 0.28
                bp.add(io.github.inkpad.core.paint.Sample(x, y, 1.0))
            }
            bp.finish()
        }
        val px = io.github.inkpad.core.paint.layerPixels(surface.commit(), w, h)
        return bitmapOf(px, w, h).asImageBitmap().also { if (previews.size < 200) previews[key] = it }
    }
    // Every brush shows the mark it makes (an eraser's, a smudge's: the shape of what it takes or moves).
    val scaled = b.copy(size = b.size.coerceIn(5.0, 24.0), stabilizer = 0.0, kind = "paint", mixing = 0.0,
        opacity = if (b.kind == "paint") b.opacity else maxOf(0.55, b.opacity), flow = if (b.kind == "blur" || b.kind == "smudge") maxOf(0.35, b.flow) else b.flow)
    val painter = io.github.inkpad.core.paint.Painter(surface, surface.commit(), scaled, color, null, null, false)
    val n = 90
    for (i in 0..n) {
        val t = i / n.toDouble()
        val x = w * (0.05 + 0.9 * t)
        val y = h / 2 + sin(t * Math.PI * 2) * h * 0.22
        painter.add(io.github.inkpad.core.paint.Sample(x, y, 0.25 + 0.75 * sin(t * Math.PI)))
    }
    painter.finish()
    val px = io.github.inkpad.core.paint.layerPixels(surface.commit(), w, h)
    return bitmapOf(px, w, h).asImageBitmap().also { if (previews.size < 200) previews[key] = it }
}

// -- colour -------------------------------------------------------------------------------------

@Composable
fun ColumnScope.ColorPanel(ui: PaintUi) {
    val p = palette
    val c = ui.color
    val hsv = remember(c) { Colors.toHsv(c[0], c[1], c[2]).let { doubleArrayOf(it[0] / 360, it[1], it[2]) } }
    // The hue is kept apart: at grey and black it cannot be read back from the colour.
    var hue by remember { mutableDoubleStateOf(hsv[0]) }
    if (hsv[1] > 0.01 && hsv[2] > 0.01 && kotlin.math.abs(hsv[0] - hue) > 0.5) hue = hsv[0]
    var mode by remember { mutableStateOf("wheel") }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Title(tr("颜色"))
        Spacer(Modifier.weight(1f))
        Linked(listOf("wheel" to tr("色环"), "square" to tr("方形"), "sliders" to tr("滑块")), mode, fill = false) { mode = it }
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.size(36.dp).clip(RoundedCornerShape(8.dp)).background(colorOf(c)).border(1.dp, p.ink(0.2f), RoundedCornerShape(8.dp)))
        var text by remember(c) { mutableStateOf(Colors.hex(c)) }
        Box(Modifier.weight(1f)) {
            Field(text, { v ->
                text = v
                Colors.parseHex(v)?.let { ui.setColor(it) }
            }, placeholder = "#RRGGBB")
        }
        SmallButton(tr("加入色板")) { ui.addSwatch(c) }
    }
    when (mode) {
        "wheel" -> HueWheel(hue, hsv[1], hsv[2]) { h, s, v -> hue = h; ui.setColor(hsvColor(h, s, v)) }
        "square" -> {
            SvSquare(hue, hsv[1], hsv[2]) { s, v -> ui.setColor(hsvColor(hue, s, v)) }
            HueBar(hue) { h -> hue = h; ui.setColor(hsvColor(h, hsv[1], hsv[2])) }
        }
        else -> {
            SliderRow(tr("色相"), hue, 0.0, 1.0, "${(hue * 360).toInt()}°") { h -> hue = h; ui.setColor(hsvColor(h, hsv[1], hsv[2])) }
            SliderRow(tr("饱和度"), hsv[1], 0.0, 1.0, pct(hsv[1])) { s -> ui.setColor(hsvColor(hue, s, hsv[2])) }
            SliderRow(tr("明度"), hsv[2], 0.0, 1.0, pct(hsv[2])) { v -> ui.setColor(hsvColor(hue, hsv[1], v)) }
            SliderRow("R", c[0], 0.0, 1.0, "${(c[0] * 255).toInt()}") { v -> ui.setColor(doubleArrayOf(v, c[1], c[2])) }
            SliderRow("G", c[1], 0.0, 1.0, "${(c[1] * 255).toInt()}") { v -> ui.setColor(doubleArrayOf(c[0], v, c[2])) }
            SliderRow("B", c[2], 0.0, 1.0, "${(c[2] * 255).toInt()}") { v -> ui.setColor(doubleArrayOf(c[0], c[1], v)) }
        }
    }
    if (ui.recent.isNotEmpty()) {
        Label(tr("最近使用"), 13f, color = p.ink(0.6f))
        ColorGrid(ui.recent.toList(), null) { ui.setColor(it) }
    }
    Label(tr("色板（长按删除）"), 13f, color = p.ink(0.6f))
    ColorGrid(ui.swatches.toList(), { i -> ui.removeSwatch(i) }) { ui.setColor(it) }
}

@Composable
private fun ColorGrid(colors: List<DoubleArray>, onLong: ((Int) -> Unit)?, onPick: (DoubleArray) -> Unit) {
    val p = palette
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp), maxItemsInEachRow = 8) {
        for ((i, c) in colors.withIndex()) {
            Box(
                Modifier.size(29.dp).clip(RoundedCornerShape(8.dp)).background(colorOf(c)).border(1.dp, p.ink(0.15f), RoundedCornerShape(8.dp))
                    .combinedClickable(onLongClick = onLong?.let { { it(i) } }) { onPick(c) },
            )
        }
    }
}

/** A hue ring with the saturation and value triangle-free square inside. */
@Composable
private fun HueWheel(hue: Double, sat: Double, value: Double, onChange: (Double, Double, Double) -> Unit) {
    val ring = remember { List(13) { i -> colorOf(hsvColor((i % 12) / 12.0, 1.0, 1.0)) } }
    Box(Modifier.fillMaxWidth().aspectRatio(1f).padding(8.dp)
        .pointerInput(hue, sat, value) {
            var part = ""
            detectDragGestures(
                onDragStart = { o ->
                    val cx = size.width / 2f; val cy = size.height / 2f
                    val r = hypot(o.x - cx, o.y - cy) / (size.width / 2f)
                    part = if (r > 0.78f) "ring" else "square"
                    pick(o, size.width.toFloat(), part, hue, sat, value, onChange)
                },
                onDrag = { ch, _ -> pick(ch.position, size.width.toFloat(), part, hue, sat, value, onChange); ch.consume() },
            )
        }
        .pointerInput(hue, sat, value) {
            detectTapGestures { o ->
                val cx = size.width / 2f
                val r = hypot(o.x - cx, o.y - cx) / cx
                pick(o, size.width.toFloat(), if (r > 0.78f) "ring" else "square", hue, sat, value, onChange)
            }
        }) {
        Canvas(Modifier.fillMaxWidth().aspectRatio(1f)) {
            val r = size.minDimension / 2
            val c = Offset(r, r)
            // Red at the top, as the hue is read (the gradient itself starts at the right).
            rotate(-90f, c) { drawCircle(GBrush.sweepGradient(ring, c), r * 0.89f, c, style = Stroke(r * 0.18f)) }
            // The square inside the ring: white to the hue across, black down.
            val side = r * 0.78f * 1.414f * 0.95f
            val tl = Offset(r - side / 2, r - side / 2)
            val sz = androidx.compose.ui.geometry.Size(side, side)
            drawRect(GBrush.horizontalGradient(listOf(Color.White, colorOf(hsvColor(hue, 1.0, 1.0))), tl.x, tl.x + side), tl, sz)
            drawRect(GBrush.verticalGradient(listOf(Color.Transparent, Color.Black), tl.y, tl.y + side), tl, sz)
            val a = hue * 2 * Math.PI - Math.PI / 2
            val hp = Offset((r + cos(a) * r * 0.89).toFloat(), (r + sin(a) * r * 0.89).toFloat())
            drawCircle(Color.White, r * 0.1f, hp, style = Stroke(3f))
            val sp = Offset(tl.x + (sat * side).toFloat(), tl.y + ((1 - value) * side).toFloat())
            drawCircle(Color.White, 9f, sp, style = Stroke(3f))
            drawCircle(Color.Black.copy(alpha = 0.4f), 11f, sp, style = Stroke(1.5f))
        }
    }
}

private fun pick(o: Offset, w: Float, part: String, hue: Double, sat: Double, value: Double, onChange: (Double, Double, Double) -> Unit) {
    val r = w / 2
    if (part == "ring") {
        var h = (atan2((o.y - r).toDouble(), (o.x - r).toDouble()) + Math.PI / 2) / (2 * Math.PI)
        if (h < 0) h += 1.0
        onChange(h, sat, value)
    } else {
        val side = r * 0.78f * 1.414f * 0.95f
        val s = ((o.x - (r - side / 2)) / side).toDouble().coerceIn(0.0, 1.0)
        val v = (1 - (o.y - (r - side / 2)) / side).toDouble().coerceIn(0.0, 1.0)
        onChange(hue, s, v)
    }
}

@Composable
private fun SvSquare(hue: Double, sat: Double, value: Double, onChange: (Double, Double) -> Unit) {
    fun at(o: Offset, w: Float, h: Float) = onChange((o.x / w).toDouble().coerceIn(0.0, 1.0), (1 - o.y / h).toDouble().coerceIn(0.0, 1.0))
    Canvas(Modifier.fillMaxWidth().aspectRatio(1.3f).clip(RoundedCornerShape(10.dp))
        .pointerInput(hue) {
            detectDragGestures(onDragStart = { at(it, size.width.toFloat(), size.height.toFloat()) }) { ch, _ ->
                at(ch.position, size.width.toFloat(), size.height.toFloat()); ch.consume()
            }
        }
        .pointerInput(hue) { detectTapGestures { at(it, size.width.toFloat(), size.height.toFloat()) } }) {
        drawRect(GBrush.horizontalGradient(listOf(Color.White, colorOf(hsvColor(hue, 1.0, 1.0)))))
        drawRect(GBrush.verticalGradient(listOf(Color.Transparent, Color.Black)))
        val sp = Offset((sat * size.width).toFloat(), ((1 - value) * size.height).toFloat())
        drawCircle(Color.White, 10f, sp, style = Stroke(3f))
    }
}

@Composable
private fun HueBar(hue: Double, onChange: (Double) -> Unit) {
    val ring = remember { List(13) { i -> colorOf(hsvColor((i % 12) / 12.0, 1.0, 1.0)) } }
    Canvas(Modifier.fillMaxWidth().height(26.dp).clip(RoundedCornerShape(13.dp))
        .pointerInput(Unit) {
            detectDragGestures(onDragStart = { onChange((it.x / size.width).toDouble().coerceIn(0.0, 1.0)) }) { ch, _ ->
                onChange((ch.position.x / size.width).toDouble().coerceIn(0.0, 1.0)); ch.consume()
            }
        }) {
        drawRect(GBrush.horizontalGradient(ring))
        drawCircle(Color.White, size.height / 2 - 2, Offset((hue * size.width).toFloat(), size.height / 2), style = Stroke(3f))
    }
}

// -- layers -------------------------------------------------------------------------------------

@Composable
fun ColumnScope.LayersPanel(ui: PaintUi) {
    val p = palette
    val doc = ui.doc
    ui.session.tick.intValue
    val layers = doc.layers
    val idx = ui.layerIndex
    val cur = layers[idx]
    Row(verticalAlignment = Alignment.CenterVertically) {
        Title(tr("图层面板"))
        Spacer(Modifier.weight(1f))
        PillButton(onClick = { addLayer(ui) }) { PIcon("plus") }
        PillButton(onClick = { duplicateLayer(ui) }) { PIcon("duplicate") }
        PillButton(enabled = idx > 0, onClick = { mergeDown(ui) }) { PIcon("merge") }
        PillButton(enabled = layers.size > 1, onClick = { deleteLayer(ui) }) { PIcon("trash", if (layers.size > 1) p.danger else p.ink(0.25f)) }
    }
    // The top layer first, as painting apps list them.
    val thumbs = remember { mutableStateMapOf<String, ImageBitmap>() }
    for (i in layers.indices.reversed()) {
        val l = layers[i]
        val chosen = i == idx
        LayerThumb(ui, l, thumbs)
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(if (chosen) p.accent.copy(alpha = 0.14f) else p.ink(0.04f))
                .combinedClickable(onDoubleClick = { ui.layerLid = l.lid; ui.dialog = "rename" }) { ui.layerLid = l.lid }
                .padding(6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (l.clip) Box(Modifier.width(3.dp).height(36.dp).background(p.accent, CircleShape))
            Box(Modifier.size(width = 52.dp, height = 40.dp).clip(RoundedCornerShape(6.dp)).background(Color(0xFFE8E8E8)).border(1.dp, p.ink(0.15f), RoundedCornerShape(6.dp))) {
                thumbs[l.id]?.let { Image(it, null, Modifier.size(width = 52.dp, height = 40.dp)) }
            }
            Column(Modifier.weight(1f)) {
                Label(l.name, 14f, if (chosen) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1)
                val extra = listOfNotNull(
                    if (l.blend != Blend.NORMAL) tr(l.blend.label) else null,
                    if (l.opacity < 1) pct(l.opacity) else null,
                    if (l.alphaLock) tr("锁定透明") else null,
                    if (l.clip) tr("剪贴") else null,
                ).joinToString(" · ")
                if (extra.isNotEmpty()) Label(extra, 12f, color = p.ink(0.55f), maxLines = 1)
            }
            PillButton(onClick = { setLayer(ui, i) { it.with(locked = !it.locked) } }) { PIcon("lock", if (l.locked) p.accent else p.ink(0.3f), 18.dp) }
            PillButton(onClick = { setLayer(ui, i) { it.with(visible = !it.visible) } }) { PIcon(if (l.visible) "eye" else "eye_off", p.ink(if (l.visible) 0.8f else 0.35f), 18.dp) }
        }
    }
    // The chosen layer's settings.
    Group(cur.name) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
            SliderRow(tr("不透明度"), cur.opacity, 0.0, 1.0, pct(cur.opacity)) { v -> setLayer(ui, idx, live = true) { it.with(opacity = v) } }
        }
        ListRow(null, tr("混合模式")) {
            DropDown(Blend.entries.map { tr(it.label) }, Blend.entries.indexOf(cur.blend)) { k -> setLayer(ui, idx) { it.with(blend = Blend.entries[k]) } }
        }
        ListRow("clip", tr("剪贴蒙版"), enabled = idx > 0) { Switch(cur.clip) { v -> if (idx > 0) setLayer(ui, idx) { it.with(clip = v) } } }
        ListRow("alpha", tr("锁定透明")) { Switch(cur.alphaLock) { v -> setLayer(ui, idx) { it.with(alphaLock = v) } } }
    }
    Group {
        ListRow("rename", tr("重命名"), onClick = { ui.dialog = "rename" })
        ListRow("up", tr("上移"), enabled = idx < layers.size - 1, onClick = { moveLayer(ui, 1) })
        ListRow("down", tr("下移"), enabled = idx > 0, onClick = { moveLayer(ui, -1) })
        ListRow("select", tr("选取内容"), onClick = { selectContents(ui) })
        ListRow("eraser", tr("清空图层"), onClick = { setLayer(ui, idx) { it.with(tiles = emptyMap()) } })
    }
}

/** Makes the layer's thumbnail off the main thread, whenever the layer changes. */
@Composable
private fun LayerThumb(ui: PaintUi, l: Layer, thumbs: MutableMap<String, ImageBitmap>) {
    LaunchedEffect(l.id) {
        if (thumbs.containsKey(l.id)) return@LaunchedEffect
        delay(120)
        val doc = ui.doc
        val bmp = withContext(Dispatchers.Default) {
            val paper = if (doc.transparent) io.github.inkpad.core.paint.argb(255, 255, 255) else doc.paperPixel
            val (px, w, h) = thumbnail(listOf(l.with(opacity = 1.0, blend = Blend.NORMAL, visible = true, clip = false)), doc.w, doc.h, paper, 104)
            bitmapOf(px, w, h).asImageBitmap()
        }
        thumbs[l.id] = bmp
    }
}

private fun setLayer(ui: PaintUi, i: Int, live: Boolean = false, fn: (Layer) -> Layer) {
    val doc = ui.doc
    val next = doc.layers.mapIndexed { k, l -> if (k == i) fn(l) else l }
    // A slider moving changes one step of undo, not one per move.
    if (live && ui.lastLive == i && System.currentTimeMillis() - ui.lastLiveAt < 800) doc.replaceLayers(next)
    else doc.setLayers(next)
    ui.lastLive = if (live) i else -1
    ui.lastLiveAt = System.currentTimeMillis()
}

fun addLayer(ui: PaintUi) {
    val doc = ui.doc
    val idx = ui.layerIndex
    val l = Layer(name = tr("图层") + " " + (doc.layers.size + 1), z = doc.zBetween(doc.layers[idx], doc.layers.getOrNull(idx + 1)))
    doc.setLayers(doc.layers.toMutableList().apply { add(idx + 1, l) })
    ui.layerLid = l.lid
}

private fun duplicateLayer(ui: PaintUi) {
    val doc = ui.doc
    val idx = ui.layerIndex
    val cur = doc.layers[idx]
    val l = cur.copy(cur.name + " " + tr("副本"), doc.zBetween(cur, doc.layers.getOrNull(idx + 1)))
    doc.setLayers(doc.layers.toMutableList().apply { add(idx + 1, l) })
    ui.layerLid = l.lid
}

private fun deleteLayer(ui: PaintUi) {
    val doc = ui.doc
    if (doc.layers.size <= 1) return
    val idx = ui.layerIndex
    val next = doc.layers.toMutableList().apply { removeAt(idx) }
    doc.setLayers(next)
    ui.layerLid = next[(idx - 1).coerceAtLeast(0)].lid
}

private fun moveLayer(ui: PaintUi, by: Int) {
    val doc = ui.doc
    val idx = ui.layerIndex
    val to = idx + by
    if (to !in doc.layers.indices) return
    val list = doc.layers.toMutableList()
    val l = list.removeAt(idx)
    list.add(to, l)
    // A new place between the neighbours there.
    list[to] = l.with(z = doc.zBetween(list.getOrNull(to - 1), list.getOrNull(to + 1)))
    doc.setLayers(list)
}

/** The layer painted into the one under it, as it shows (its mode, opacity and clipping). */
private fun mergeDown(ui: PaintUi) {
    val doc = ui.doc
    val idx = ui.layerIndex
    if (idx <= 0) return
    val below = doc.layers[idx - 1]
    val top = doc.layers[idx]
    if (below.locked || top.locked) { ui.app.show(tr("图层已锁定")); return }
    ui.busyText = tr("正在合并…")
    io.github.inkpad.io.background(ui.app, tr("合并失败"), {
        val keys = below.tiles.keys + top.tiles.keys
        val out = HashMap<Long, Tile>()
        val buf = IntArray(io.github.inkpad.core.paint.TILE * io.github.inkpad.core.paint.TILE)
        // The top one as it shows on the one below: its mode, its opacity, clipped if it clips.
        val pair = listOf(below.with(opacity = 1.0, blend = Blend.NORMAL, visible = true, clip = false), top.with(visible = true))
        for (k in keys) {
            java.util.Arrays.fill(buf, 0)
            io.github.inkpad.core.paint.compositeTile(pair, k, buf)
            if (buf.any { it != 0 }) out[k] = Tile(buf.copyOf())
        }
        ui.mergeResult = out
    }) {
        ui.busyText = null
        val out = ui.mergeResult ?: return@background
        ui.mergeResult = null
        if (doc !== ui.doc) return@background
        val list = doc.layers.toMutableList()
        val bi = list.indexOfFirst { it.lid == below.lid }
        val ti = list.indexOfFirst { it.lid == top.lid }
        if (bi < 0 || ti < 0) return@background
        list[bi] = list[bi].with(tiles = out)
        list.removeAt(ti)
        doc.setLayers(list)
        ui.layerLid = below.lid
    }
}

private fun selectContents(ui: PaintUi) {
    val doc = ui.doc
    val l = ui.layer
    val s = Selection(doc.w, doc.h)
    for ((k, t) in l.tiles) {
        val px = t.px
        val tx = io.github.inkpad.core.paint.tileX(k) * io.github.inkpad.core.paint.TILE
        val ty = io.github.inkpad.core.paint.tileY(k) * io.github.inkpad.core.paint.TILE
        for (i in px.indices) {
            val a = px[i] ushr 24
            if (a > 0) s.set(tx + i % io.github.inkpad.core.paint.TILE, ty + i / io.github.inkpad.core.paint.TILE, a)
        }
    }
    ui.selection = if (s.empty) null else s
    ui.tool = "select"
}

// -- adjustments --------------------------------------------------------------------------------

@Composable
fun ColumnScope.AdjustPanel(ui: PaintUi) {
    val p = palette
    var kind by remember { mutableStateOf("blur") }
    val values = remember(kind) { mutableStateMapOf<String, Double>() }
    var tick by remember { mutableIntStateOf(0) }
    fun v(k: String, d: Double) = values[k] ?: d
    fun set(k: String, x: Double) { values[k] = x; tick++ }
    Title(tr("调整"))
    DropDown(Filters.LIST.map { tr(it.second) }, Filters.LIST.indexOfFirst { it.first == kind }) { kind = Filters.LIST[it].first; ui.view?.preview(0, null) }
    Label(tr(when (kind) {
        "blur" -> "让整个图层（或选区内）一起变柔和，用来虚化背景、柔化阴影。只想模糊一小块，请用工具栏里的模糊笔。"
        "sharpen" -> "让边缘和细节更清楚。"
        "hsb" -> "整体改变颜色、鲜艳程度和明暗。"
        "curves" -> "细调明暗和对比度：拖高变亮，拖低变暗。"
        "balance" -> "让阴影、中间调、高光偏冷或偏暖。"
        "invert" -> "颜色反转，像底片。"
        "gray" -> "变成黑白。"
        "noise" -> "加上细小的颗粒。"
        else -> ""
    }), 13f, color = p.ink(0.65f), maxLines = 4)
    // What it works on, said plainly.
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(9.dp)).background(p.accent.copy(alpha = 0.10f)).padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        PIcon("layers", p.accent, 16.dp)
        Label(trf(if (ui.selection != null) "作用于：图层「%s」的选区内" else "作用于：整个图层「%s」", ui.layer.name), 13f, color = p.ink(0.85f), maxLines = 2)
    }
    when (kind) {
        "blur" -> SliderRow(tr("半径"), v("r", 4.0), 0.5, 60.0, "%.1f".format(v("r", 4.0))) { set("r", it) }
        "sharpen" -> {
            SliderRow(tr("半径"), v("r", 2.0), 0.5, 20.0, "%.1f".format(v("r", 2.0))) { set("r", it) }
            SliderRow(tr("数量"), v("a", 0.8), 0.0, 3.0, pct(v("a", 0.8))) { set("a", it) }
        }
        "hsb" -> {
            SliderRow(tr("色相"), v("h", 0.0), -0.5, 0.5, "${(v("h", 0.0) * 360).toInt()}°") { set("h", it) }
            SliderRow(tr("饱和度"), v("s", 0.0), -1.0, 1.0, pct(v("s", 0.0))) { set("s", it) }
            SliderRow(tr("亮度"), v("b", 0.0), -1.0, 1.0, pct(v("b", 0.0))) { set("b", it) }
        }
        "curves" -> {
            Label(tr("拖动曲线上的点"), 13f, color = p.ink(0.6f))
            CurveEditor(listOf(v("c1", 0.25), v("c2", 0.5), v("c3", 0.75))) { i, y -> set("c${i + 1}", y) }
        }
        "balance" -> {
            for ((k, name) in listOf("s" to tr("阴影"), "m" to tr("中间调"), "h" to tr("高光"))) {
                Label(name, 13f, FontWeight.SemiBold)
                SliderRow(tr("青 ↔ 红"), v(k + "r", 0.0), -1.0, 1.0, pct(v(k + "r", 0.0))) { set(k + "r", it) }
                SliderRow(tr("品红 ↔ 绿"), v(k + "g", 0.0), -1.0, 1.0, pct(v(k + "g", 0.0))) { set(k + "g", it) }
                SliderRow(tr("黄 ↔ 蓝"), v(k + "b", 0.0), -1.0, 1.0, pct(v(k + "b", 0.0))) { set(k + "b", it) }
            }
        }
        "noise" -> SliderRow(tr("数量"), v("a", 0.1), 0.0, 1.0, pct(v("a", 0.1))) { set("a", it) }
        else -> {}
    }
    val fn: (IntArray, Int, Int) -> IntArray = { px, w, h ->
        when (kind) {
            "blur" -> Filters.blur(px, w, h, v("r", 4.0))
            "sharpen" -> Filters.sharpen(px, w, h, v("r", 2.0), v("a", 0.8))
            "hsb" -> Filters.hsb(px, v("h", 0.0) * 360, v("s", 0.0), v("b", 0.0))
            "curves" -> Filters.curves(px, Filters.curveTable(listOf(doubleArrayOf(0.0, 0.0), doubleArrayOf(0.25, v("c1", 0.25)), doubleArrayOf(0.5, v("c2", 0.5)), doubleArrayOf(0.75, v("c3", 0.75)), doubleArrayOf(1.0, 1.0))))
            "balance" -> Filters.balance(px, doubleArrayOf(v("sr", 0.0), v("sg", 0.0), v("sb", 0.0)), doubleArrayOf(v("mr", 0.0), v("mg", 0.0), v("mb", 0.0)), doubleArrayOf(v("hr", 0.0), v("hg", 0.0), v("hb", 0.0)))
            "invert" -> Filters.invert(px)
            "gray" -> Filters.gray(px)
            "noise" -> Filters.noise(px, w, v("a", 0.1))
            else -> px
        }
    }
    // The preview follows the sliders, made off the main thread a moment after they stop.
    var result by remember { mutableStateOf<Map<Long, Tile>?>(null) }
    var original by remember { mutableStateOf(false) }
    val idx = ui.layerIndex
    LaunchedEffect(kind, tick, idx) {
        delay(160)
        val doc = ui.doc
        val l = doc.layers[idx]
        val sel = ui.selection
        val tiles = withContext(Dispatchers.Default) { Filters.apply(l.tiles, doc.w, doc.h, sel) { fn(it, doc.w, doc.h) } }
        result = tiles
        original = false
        ui.view?.preview(idx, tiles)
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SmallButton(tr("对比原图"), accent = original, enabled = result != null) {
            original = !original
            if (original) ui.view?.preview(0, null) else result?.let { ui.view?.preview(idx, it) }
        }
        Spacer(Modifier.weight(1f))
        SmallButton(tr("取消")) { ui.view?.preview(0, null); ui.panel = null }
        SmallButton(tr("应用"), accent = true, enabled = result != null) {
            val doc = ui.doc
            val r = result ?: return@SmallButton
            if (ui.layer.locked) { ui.app.show(tr("图层已锁定")); return@SmallButton }
            ui.view?.preview(0, null)
            doc.setLayers(doc.layers.mapIndexed { i, l -> if (i == idx) l.with(tiles = r) else l })
            ui.panel = null
        }
    }
}

/** Three points on the diagonal to drag up and down: shadows, midtones, highlights. */
@Composable
private fun CurveEditor(ys: List<Double>, onChange: (Int, Double) -> Unit) {
    val p = palette
    Canvas(Modifier.fillMaxWidth().aspectRatio(1.4f).clip(RoundedCornerShape(8.dp)).background(p.ink(0.05f))
        .pointerInput(Unit) {
            var which = 0
            detectDragGestures(onDragStart = { o -> which = ((o.x / size.width) * 4 - 1).toInt().coerceIn(0, 2).let { n -> listOf(0, 1, 2).minBy { kotlin.math.abs((it + 1) / 4f * size.width - o.x) } }; onChange(which, (1 - o.y / size.height).toDouble().coerceIn(0.0, 1.0)) }) { ch, _ ->
                onChange(which, (1 - ch.position.y / size.height).toDouble().coerceIn(0.0, 1.0)); ch.consume()
            }
        }) {
        val w = size.width; val h = size.height
        for (i in 1..3) {
            drawLine(p.ink(0.1f), Offset(w * i / 4, 0f), Offset(w * i / 4, h))
            drawLine(p.ink(0.1f), Offset(0f, h * i / 4), Offset(w, h * i / 4))
        }
        val table = Filters.curveTable(listOf(doubleArrayOf(0.0, 0.0)) + ys.mapIndexed { i, y -> doubleArrayOf((i + 1) / 4.0, y) } + listOf(doubleArrayOf(1.0, 1.0)))
        val path = androidx.compose.ui.graphics.Path()
        for (x in 0..255) {
            val px = w * x / 255f; val py = h * (1 - table[x] / 255f)
            if (x == 0) path.moveTo(px, py) else path.lineTo(px, py)
        }
        drawPath(path, p.accent, style = Stroke(3f))
        for ((i, y) in ys.withIndex()) drawCircle(p.accent, 9f, Offset(w * (i + 1) / 4, (h * (1 - y)).toFloat()))
    }
}

// -- symmetry and rulers ------------------------------------------------------------------------

@Composable
fun ColumnScope.SymmetryPanel(ui: PaintUi) {
    val p = palette
    Row(verticalAlignment = Alignment.CenterVertically) {
        Title(tr("对称"))
        Spacer(Modifier.weight(1f))
        Switch(ui.symmetryOn) { ui.symmetryOn = it; ui.view?.invalidate() }
    }
    val s = ui.symmetry
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        for ((k, label) in Symmetry.KINDS) {
            val chosen = ui.symmetryOn && s.kind == k
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(9.dp)).background(if (chosen) p.accent.copy(alpha = 0.14f) else Color.Transparent)
                    .clickable { ui.symmetry = s.copy(kind = k); ui.symmetryOn = true }.padding(horizontal = 8.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                SymmetryPicture(k, s.count, Modifier.size(40.dp))
                Column(Modifier.weight(1f)) {
                    Label(tr(label), 14f, if (chosen) FontWeight.SemiBold else FontWeight.Normal)
                    Label(tr(Symmetry.NOTES[k] ?: ""), 12f, color = p.ink(0.6f), maxLines = 2)
                }
                if (chosen) PIcon("check", p.accent, 18.dp)
            }
        }
    }
    if (s.kind == "radial" || s.kind == "kaleido") {
        SliderRow(tr("份数"), s.count.toDouble(), 2.0, 16.0, "${s.count}") { ui.symmetry = s.copy(count = it.toInt()); ui.view?.invalidate() }
    }
    SliderRow(tr("角度"), s.angle, 0.0, 180.0, "${s.angle.toInt()}°") { ui.symmetry = s.copy(angle = it); ui.view?.invalidate() }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        SmallButton(if (ui.editingGuide == "symmetry") tr("完成调整") else tr("拖动对称轴"), accent = ui.editingGuide == "symmetry") {
            ui.editingGuide = if (ui.editingGuide == "symmetry") null else "symmetry"
            ui.symmetryOn = true
            ui.view?.invalidate()
        }
        SmallButton(tr("居中")) { ui.symmetry = s.copy(cx = ui.doc.w / 2.0, cy = ui.doc.h / 2.0, angle = 0.0); ui.view?.invalidate() }
    }
}

/** A small mark (a hook, so that turned and mirrored copies look different) drawn through a kind of symmetry. */
@Composable
private fun SymmetryPicture(kind: String, count: Int, modifier: Modifier) {
    val p = palette
    val ink = p.ink(0.85f)
    val guide = p.accent.copy(alpha = 0.5f)
    Canvas(modifier.clip(RoundedCornerShape(8.dp)).background(p.ink(0.06f))) {
        val w = size.width; val h = size.height
        val sym = Symmetry(kind, w / 2.0, h / 2.0, 0.0, count.coerceIn(2, 8))
        for (g in sym.guides(w.toDouble())) {
            drawLine(guide, Offset(g[0].toFloat(), g[1].toFloat()), Offset(g[2].toFloat(), g[3].toFloat()), 1.5f)
        }
        // A hook: up from near the centre, then curling to the right.
        val hook = (0..12).map { i ->
            val t = i / 12.0
            doubleArrayOf(w * (0.58 + 0.16 * t * t), h * (0.42 - 0.28 * t + 0.1 * t * t * t))
        }
        for (m in sym.maps()) {
            val path = androidx.compose.ui.graphics.Path()
            for ((i, q) in hook.withIndex()) {
                val x = m.x(q[0], q[1]).toFloat(); val y = m.y(q[0], q[1]).toFloat()
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            drawPath(path, ink, style = Stroke(2.2f * density / 1.5f, cap = androidx.compose.ui.graphics.StrokeCap.Round))
        }
    }
}

@Composable
fun ColumnScope.RulerPanel(ui: PaintUi) {
    val p = palette
    Row(verticalAlignment = Alignment.CenterVertically) {
        Title(tr("尺规"))
        Spacer(Modifier.weight(1f))
        Switch(ui.rulerOn) { on ->
            ui.rulerOn = on
            if (on && ui.ruler == null) ui.ruler = Ruler.default("line", ui.doc.w, ui.doc.h)
            ui.view?.invalidate()
        }
    }
    Label(tr("打开后笔画会贴着尺子画"), 13f, color = p.ink(0.6f))
    Group {
        for ((k, label) in Ruler.KINDS) {
            ListRow(null, tr(label), onClick = { ui.ruler = Ruler.default(k, ui.doc.w, ui.doc.h); ui.rulerOn = true; ui.view?.invalidate() }) {
                if (ui.rulerOn && ui.ruler?.kind == k) PIcon("check", p.accent, 18.dp)
            }
        }
    }
    SmallButton(if (ui.editingGuide == "ruler") tr("完成调整") else tr("拖动尺子的控制点"), accent = ui.editingGuide == "ruler", enabled = ui.ruler != null) {
        ui.editingGuide = if (ui.editingGuide == "ruler") null else "ruler"
        ui.rulerOn = true
        ui.view?.invalidate()
    }
}

// -- reference pictures -------------------------------------------------------------------------

@Composable
fun ColumnScope.RefPanel(ui: PaintUi) {
    val p = palette
    val doc = ui.doc
    ui.session.tick.intValue
    var refsTick by remember { mutableIntStateOf(0) }
    refsTick
    Row(verticalAlignment = Alignment.CenterVertically) {
        Title(tr("参考图"))
        Spacer(Modifier.weight(1f))
        SmallButton(tr("添加图片")) {
            io.github.inkpad.Files.open(arrayOf("image/*")) { uris ->
                val uri = uris.firstOrNull() ?: return@open
                io.github.inkpad.io.background(ui.app, tr("无法读取图片"), {
                    val f = io.github.inkpad.Files.copyIn(uri)
                    val bytes = f.readBytes()
                    f.delete()
                    // Kept as it came if the system can read it; anything else is not a picture.
                    android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: error(tr("不是图片"))
                    ui.pendingRef = bytes
                }) {
                    ui.pendingRef?.let { doc.addRef(ImageData(ByteSource(it))) }
                    ui.pendingRef = null
                    ui.refIndex = doc.refs.size - 1
                    ui.showRef = true
                    refsTick++
                }
            }
        }
    }
    if (doc.refs.isEmpty()) Label(tr("参考图浮在画面上方，可以拖动、缩放，也可以从中取色。参考图随画作保存，但不会被导出。"), 13f, color = p.ink(0.6f))
    SwitchRow(tr("显示参考窗口"), ui.showRef) { ui.showRef = it }
    for ((i, r) in doc.refs.withIndex()) {
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(9.dp)).background(if (i == ui.refIndex) p.accent.copy(alpha = 0.14f) else Color.Transparent)
            .clickable { ui.refIndex = i; ui.showRef = true }.padding(6.dp), verticalAlignment = Alignment.CenterVertically) {
            val img = remember(r.id) { refBitmap(r.data, 160)?.asImageBitmap() }
            if (img != null) Image(img, null, Modifier.size(width = 64.dp, height = 48.dp).clip(RoundedCornerShape(5.dp)))
            Label(tr("参考图") + " ${i + 1}", 14f, modifier = Modifier.weight(1f).padding(start = 8.dp))
            PillButton(onClick = { doc.removeRef(r); ui.refIndex = 0; refsTick++ }) { PIcon("trash", p.danger, 18.dp) }
        }
    }
}

fun refBitmap(data: ImageData, side: Int): Bitmap? {
    val bytes = data.source.read(0, data.size.toInt())
    val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
    android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
    var sample = 1
    while (maxOf(o.outWidth, o.outHeight) / (sample * 2) >= side) sample *= 2
    return android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, android.graphics.BitmapFactory.Options().apply { inSampleSize = sample })
}

// -- canvas and the rest ------------------------------------------------------------------------

/** A group of rows on a faint card, as settings lists are drawn. */
@Composable
fun Group(title: String? = null, content: @Composable ColumnScope.() -> Unit) {
    val p = palette
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (title != null) Label(title, 12f, FontWeight.SemiBold, color = p.ink(0.5f), modifier = Modifier.padding(start = 4.dp))
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(p.ink(0.045f)), content = content)
    }
}

/** One row of a group: an icon, what it does, and something at its end. */
@Composable
fun ListRow(icon: String?, text: String, enabled: Boolean = true, onClick: (() -> Unit)? = null, end: @Composable () -> Unit = {}) {
    val p = palette
    Row(
        Modifier.fillMaxWidth().height(46.dp).then(if (onClick != null) Modifier.clickable(enabled = enabled, onClick = onClick) else Modifier)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (icon != null) PIcon(icon, p.ink(if (enabled) 0.75f else 0.3f), 20.dp)
        Label(text, 14f, color = p.ink(if (enabled) 1f else 0.35f), modifier = Modifier.weight(1f), maxLines = 1)
        end()
    }
}

/** Choices side by side, the chosen one filled: wraps when they do not fit. */
@Composable
fun <T> Chips(entries: List<Pair<T, String>>, value: T, onPick: (T) -> Unit) {
    val p = palette
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for ((k, label) in entries) {
            val on = k == value
            Box(Modifier.height(32.dp).clip(RoundedCornerShape(16.dp)).background(if (on) p.accent else p.ink(0.07f))
                .clickable { onPick(k) }.padding(horizontal = 12.dp), contentAlignment = Alignment.Center) {
                Label(label, 13f, if (on) FontWeight.SemiBold else FontWeight.Normal, color = if (on) Color.White else p.ink(0.85f), maxLines = 1)
            }
        }
    }
}

@Composable
fun ColumnScope.MorePanel(ui: PaintUi) {
    val p = palette
    val doc = ui.doc
    ui.session.tick.intValue
    Group(tr("画布")) {
        ListRow("canvas", tr("画布大小"), onClick = { ui.dialog = "canvas"; ui.panel = null }) { Label("${doc.w} × ${doc.h}", 13f, color = p.ink(0.5f)) }
        ListRow("flip", tr("水平翻转画布"), onClick = { flipCanvas(ui, true) })
        ListRow("flip", tr("垂直翻转画布"), onClick = { flipCanvas(ui, false) })
        ListRow("alpha", tr("透明背景")) { Switch(doc.transparent) { doc.setCanvas(transparent = it) } }
    }
    if (!doc.transparent) {
        Group(tr("纸张")) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (hex in listOf("#FFFFFF", "#F7F1E3", "#FFF8E7", "#E8E8E8", "#2B2B2B", "#000000")) {
                        val c = Colors.parseHex(hex)!!
                        val on = Colors.hex(doc.bg) == hex
                        Box(Modifier.size(30.dp).clip(CircleShape).background(colorOf(c)).border(if (on) 3.dp else 1.dp, if (on) p.accent else p.ink(0.2f), CircleShape)
                            .clickable { doc.setCanvas(bg = c) })
                    }
                }
                Chips(io.github.inkpad.core.paint.PaperTexture.KINDS.map { it.first to tr(it.second) }, doc.paper) { doc.setCanvas(paper = it) }
            }
        }
    }
    Group(tr("视图")) {
        ListRow("fit_all", tr("适合屏幕"), onClick = { ui.view?.fit() })
        ListRow("search", tr("实际大小（100%）"), onClick = { ui.view?.actualSize() })
        ListRow("flip", tr("镜像视图"), onClick = { ui.view?.flip() })
        ListRow("expand", tr("全屏"), onClick = { ui.fullscreen = true; ui.panel = null })
    }
    Group(tr("缩时录像")) {
        ListRow("film", tr("录制绘画过程")) { Switch(ui.record) { ui.setOption("paint_record", it) } }
        ListRow("play", tr("播放"), enabled = doc.frames.isNotEmpty(), onClick = { ui.dialog = "timelapse"; ui.panel = null }) {
            Label(trf("%d 帧", doc.frames.size), 13f, color = p.ink(0.5f))
        }
        ListRow("export", tr("导出视频"), enabled = doc.frames.size > 1, onClick = { PaintExport.mp4(ui) })
        ListRow("trash", tr("清除录像"), enabled = doc.frames.isNotEmpty(), onClick = { doc.frames.clear(); doc.touch() })
    }
    Group(tr("输入")) {
        ListRow("hand", tr("手指也能使用工具（没有笔时打开）")) { Switch(ui.fingerPaint) { ui.setOption("paint_finger", it) } }
        ListRow("shapes", tr("画完按住，变成规整图形")) { Switch(ui.quickShape) { ui.setOption("paint_quickshape", it) } }
        ListRow("rotate_cw", tr("双指旋转画布")) { Switch(ui.rotateView) { ui.setOption("paint_rotate", it) } }
        Column(Modifier.padding(start = 12.dp, end = 12.dp, bottom = 8.dp)) {
            SliderRow(tr("压感曲线"), ui.pressureCurve, 0.3, 3.0, "%.1f".format(ui.pressureCurve)) { ui.setOption("paint_pressure", it) }
        }
    }
    Label(tr("两指点按撤销，三指点按重做，四指点按全屏；手指长按取色。"), 12f, color = p.ink(0.5f), modifier = Modifier.padding(horizontal = 4.dp))
}

/** The whole canvas mirrored, every layer, as one step. */
private fun flipCanvas(ui: PaintUi, horizontal: Boolean) {
    val doc = ui.doc
    if (ui.view?.busy() == true) return
    ui.busyText = tr("正在翻转…")
    val w = doc.w; val h = doc.h
    val layers = doc.layers
    var out: List<Layer>? = null
    io.github.inkpad.io.background(ui.app, tr("翻转失败"), {
        out = layers.map { l ->
            if (l.tiles.isEmpty()) l else {
                val px = io.github.inkpad.core.paint.layerPixels(l.tiles, w, h)
                val f = IntArray(px.size)
                for (y in 0 until h) for (x in 0 until w) f[y * w + x] = if (horizontal) px[y * w + (w - 1 - x)] else px[(h - 1 - y) * w + x]
                l.with(tiles = io.github.inkpad.core.paint.tilesOf(f, w, h))
            }
        }
    }) {
        ui.busyText = null
        val o = out ?: return@background
        if (doc === ui.doc && doc.layers === layers) doc.setLayers(o)
    }
}
