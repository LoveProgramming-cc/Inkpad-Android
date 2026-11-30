package io.github.inkpad.paint

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import io.github.inkpad.AppModel
import io.github.inkpad.core.EXT
import io.github.inkpad.core.Store
import io.github.inkpad.core.paint.Colors
import io.github.inkpad.core.paint.PAINT_MAX_SIDE
import io.github.inkpad.core.paint.PaintDocument
import io.github.inkpad.core.paint.PaperTexture
import io.github.inkpad.core.tr
import io.github.inkpad.ui.DialogButton
import io.github.inkpad.ui.DialogCard
import io.github.inkpad.ui.Field
import io.github.inkpad.ui.Label
import io.github.inkpad.ui.Linked
import io.github.inkpad.ui.PillButton
import io.github.inkpad.ui.Prompt
import io.github.inkpad.ui.Switch
import io.github.inkpad.ui.palette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt

/** The most pixels a painting may have: 4096 × 4096 (its layers and undo have to fit in memory). */
const val PAINT_MAX_AREA = 4096 * 4096

class PaintSpec(val title: String, val w: Int, val h: Int, val bg: DoubleArray, val paper: String, val transparent: Boolean)

/** Sizes offered, by what they are for. */
private val SIZES = listOf(
    Triple("正方形", 2048, 2048),
    Triple("屏幕横向", 2560, 1600),
    Triple("屏幕竖向", 1600, 2560),
    Triple("手机壁纸", 1080, 1920),
    Triple("视频 16:9", 1920, 1080),
    Triple("A4 打印", 2480, 3508),
    Triple("A5 打印", 1748, 2480),
    Triple("大正方形", 4096, 4096),
)

private val PAPER_COLORS = listOf("#FFFFFF", "#F7F1E3", "#FFF8E7", "#E8E8E8", "#2B2B2B", "#000000")

private fun limitText(w: Int, h: Int): String? = when {
    w < 16 || h < 16 -> tr("边长至少 16 像素")
    w > PAINT_MAX_SIDE || h > PAINT_MAX_SIDE -> tr("边长最多 %d 像素").replace("%d", PAINT_MAX_SIDE.toString())
    w.toLong() * h > PAINT_MAX_AREA -> tr("画布太大：最多约 1680 万像素")
    else -> null
}

/** The new painting: its title, its size (by what it is for, or typed), and its paper. */
@Composable
fun NewPaintDialog(app: AppModel, done: (PaintSpec?) -> Unit) {
    val p = palette
    var title by remember { mutableStateOf("") }
    var w by remember { mutableStateOf("2048") }
    var h by remember { mutableStateOf("2048") }
    var bg by remember { mutableStateOf(doubleArrayOf(1.0, 1.0, 1.0)) }
    var paper by remember { mutableStateOf("blank") }
    var transparent by remember { mutableStateOf(false) }
    DialogCard({ done(null) }, width = 560) {
        Label(tr("新建绘画"), 18f, FontWeight.SemiBold)
        Field(title, { title = it }, placeholder = tr("未命名绘画"))

        Label(tr("画布大小"), 14f, FontWeight.SemiBold)
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for (row in SIZES.chunked(4)) Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for ((name, sw, sh) in row) {
                    val on = w == sw.toString() && h == sh.toString()
                    Column(
                        Modifier.weight(1f).clip(RoundedCornerShape(12.dp))
                            .background(if (on) p.accent.copy(alpha = 0.14f) else p.ink(0.05f))
                            .border(1.5.dp, if (on) p.accent else Color.Transparent, RoundedCornerShape(12.dp))
                            .clickable { w = sw.toString(); h = sh.toString() }.padding(vertical = 8.dp, horizontal = 4.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        // The canvas' shape, to scale.
                        Box(Modifier.height(40.dp).width(40.dp), contentAlignment = Alignment.Center) {
                            val k = 36f / maxOf(sw, sh)
                            Box(Modifier.width((sw * k).dp).height((sh * k).dp).clip(RoundedCornerShape(3.dp))
                                .background(if (on) p.accent.copy(alpha = 0.35f) else p.ink(0.14f)))
                        }
                        Label(tr(name), 13f, if (on) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1)
                        Label("$sw × $sh", 11f, color = p.ink(0.55f), maxLines = 1)
                    }
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Label(tr("自定义"), 13f, color = p.ink(0.6f))
            Box(Modifier.weight(1f)) { Field(w, { w = it.filter(Char::isDigit).take(5) }, placeholder = tr("宽")) }
            Label("×", 15f, color = p.ink(0.6f))
            Box(Modifier.weight(1f)) { Field(h, { h = it.filter(Char::isDigit).take(5) }, placeholder = tr("高")) }
            Label("px", 13f, color = p.ink(0.6f))
            // Turn it: width and height swapped.
            PillButton(onClick = { val t = w; w = h; h = t }) { io.github.inkpad.ui.Icon("rotate_cw", size = 18.dp) }
        }
        val wi = w.toIntOrNull() ?: 0
        val hi = h.toIntOrNull() ?: 0
        val problem = limitText(wi, hi)
        if (problem != null) Label(problem, 13f, color = p.danger)

        Label(tr("纸张"), 14f, FontWeight.SemiBold)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            for (hex in PAPER_COLORS) {
                val c = Colors.parseHex(hex)!!
                val on = !transparent && Colors.hex(bg) == hex
                Box(Modifier.size(34.dp).clip(CircleShape).background(colorOf(c))
                    .border(if (on) 3.dp else 1.dp, if (on) p.accent else p.ink(0.2f), CircleShape).clickable { bg = c; transparent = false })
            }
            // Transparent: a checkerboard, as transparency shows everywhere.
            Box(Modifier.size(34.dp).clip(CircleShape).border(if (transparent) 3.dp else 1.dp, if (transparent) p.accent else p.ink(0.2f), CircleShape)
                .clickable { transparent = true }) {
                androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
                    val n = 4; val cell = size.width / n
                    for (y in 0 until n) for (x in 0 until n) drawRect(if ((x + y) % 2 == 0) Color(0xFFD6D6D6) else Color.White,
                        androidx.compose.ui.geometry.Offset(x * cell, y * cell), androidx.compose.ui.geometry.Size(cell, cell))
                }
            }
            Label(if (transparent) tr("透明背景") else "", 13f, color = p.ink(0.6f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for ((kind, name) in PaperTexture.KINDS) {
                val on = paper == kind && !transparent
                Column(
                    Modifier.weight(1f).clip(RoundedCornerShape(12.dp))
                        .background(if (on) p.accent.copy(alpha = 0.14f) else p.ink(0.05f))
                        .border(1.5.dp, if (on) p.accent else Color.Transparent, RoundedCornerShape(12.dp))
                        .clickable(enabled = !transparent) { paper = kind }.padding(6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    PaperSample(kind, if (transparent) doubleArrayOf(0.85, 0.85, 0.85) else bg, Modifier.fillMaxWidth().height(40.dp).clip(RoundedCornerShape(8.dp)))
                    Label(tr(name), 12f, color = if (transparent) p.ink(0.35f) else p.ink, maxLines = 1)
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Spacer(Modifier.weight(1f))
            DialogButton(tr("取消")) { done(null) }
            DialogButton(tr("创建"), suggested = true, enabled = problem == null) {
                done(PaintSpec(title.trim(), wi, hi, bg, paper, transparent))
            }
        }
    }
}

/** A patch of a paper, at its real grain. */
@Composable
private fun PaperSample(kind: String, bg: DoubleArray, modifier: Modifier) {
    // Made off the main thread: a texture takes a moment to set up, and the dialog should not wait for it.
    val img by androidx.compose.runtime.produceState<ImageBitmap?>(null, kind, bg.toList()) {
        value = withContext(Dispatchers.Default) {
            val w = 160; val h = 60
            val base = io.github.inkpad.core.paint.paperColor(bg, false)
            val tex = PaperTexture.of(kind)
            val px = IntArray(w * h) { i -> tex?.apply(base, i % w, i / w) ?: base }
            bitmapOf(px, w, h).asImageBitmap()
        }
    }
    Box(modifier.background(colorOf(bg))) { img?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) } }
}

/** Make the painting in [folder] and open it. */
fun createPainting(app: AppModel, folder: File, spec: PaintSpec) {
    try {
        val f = Store.unique(folder, spec.title.replace("/", "-").ifBlank { tr("未命名绘画") }, EXT)
        PaintDocument.create(spec.w, spec.h, spec.bg, spec.paper, spec.transparent).save(f)
        app.open(f)
    } catch (e: Exception) {
        app.alert = tr("无法创建") + "\n" + e.message
    }
}

/** The dialogs over the painting. */
@Composable
fun PaintDialogs(ui: PaintUi, which: String) {
    when (which) {
        "rename" -> Prompt(tr("图层名称"), ui.layer.name) { name ->
            ui.dialog = null
            if (!name.isNullOrBlank()) {
                val i = ui.layerIndex
                ui.doc.setLayers(ui.doc.layers.mapIndexed { k, l -> if (k == i) l.with(name = name.trim()) else l })
            }
        }
        "rename_painting" -> Prompt(tr("重命名"), ui.session.title) { name ->
            ui.dialog = null
            if (!name.isNullOrBlank()) {
                ui.session.save(wait = true)
                try {
                    ui.session.moved(ui.app.store.rename(ui.session.file, name))
                    ui.doc.touch()   // the cover shows the name
                    ui.session.tick.intValue++
                } catch (e: Exception) {
                    ui.app.alert = e.message
                }
            }
        }
        "canvas" -> CanvasDialog(ui)
        "timelapse" -> TimelapseDialog(ui)
        else -> ui.dialog = null
    }
}

@Composable
private fun CanvasDialog(ui: PaintUi) {
    val p = palette
    val doc = ui.doc
    var w by remember { mutableStateOf(doc.w.toString()) }
    var h by remember { mutableStateOf(doc.h.toString()) }
    var anchor by remember { mutableIntStateOf(4) }      // 0..8, row by row; 4 is the middle
    var scale by remember { mutableStateOf(false) }
    DialogCard({ ui.dialog = null }, width = 420) {
        Label(tr("画布大小"), 18f, FontWeight.SemiBold)
        Linked(listOf(false to tr("裁剪 / 扩展"), true to tr("缩放图像")), scale, fill = true) { scale = it }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.weight(1f)) { Field(w, { w = it.filter(Char::isDigit).take(5) }) }
            Label("×", 15f)
            Box(Modifier.weight(1f)) { Field(h, { h = it.filter(Char::isDigit).take(5) }) }
        }
        val wi = w.toIntOrNull() ?: 0
        val hi = h.toIntOrNull() ?: 0
        val problem = limitText(wi, hi)
        if (problem != null) Label(problem, 13f, color = p.danger)
        if (!scale) {
            Label(tr("原画布放在"), 13f, color = p.ink(0.6f))
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                for (r in 0..2) Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (c in 0..2) {
                        val i = r * 3 + c
                        Box(Modifier.size(34.dp).clip(RoundedCornerShape(6.dp)).background(if (anchor == i) p.accent else p.ink(0.08f)).clickable { anchor = i })
                    }
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Spacer(Modifier.weight(1f))
            DialogButton(tr("取消")) { ui.dialog = null }
            DialogButton(tr("确定"), suggested = true, enabled = problem == null && (wi != doc.w || hi != doc.h)) {
                ui.dialog = null
                resizeCanvas(ui, wi, hi, if (scale) -1 else anchor)
            }
        }
    }
}

/** A new size for the canvas: every layer cropped or extended around [anchor], or (anchor -1) scaled. */
private fun resizeCanvas(ui: PaintUi, nw: Int, nh: Int, anchor: Int) {
    val doc = ui.doc
    if (ui.view?.busy() == true) return
    val w = doc.w; val h = doc.h
    val layers = doc.layers
    val dx = if (anchor < 0) 0 else when (anchor % 3) { 0 -> 0; 1 -> (nw - w) / 2; else -> nw - w }
    val dy = if (anchor < 0) 0 else when (anchor / 3) { 0 -> 0; 1 -> (nh - h) / 2; else -> nh - h }
    ui.busyText = tr("正在调整画布…")
    var out: List<io.github.inkpad.core.paint.Layer>? = null
    io.github.inkpad.io.background(ui.app, tr("调整失败"), {
        out = layers.map { l ->
            if (l.tiles.isEmpty()) l else {
                val px = io.github.inkpad.core.paint.layerPixels(l.tiles, w, h)
                val n = IntArray(nw * nh)
                if (anchor < 0) {
                    val sx = w.toDouble() / nw; val sy = h.toDouble() / nh
                    for (y in 0 until nh) for (x in 0 until nw) n[y * nw + x] = io.github.inkpad.core.paint.sample(px, w, h, (x + 0.5) * sx - 0.5, (y + 0.5) * sy - 0.5)
                } else {
                    for (y in 0 until nh) {
                        val oy = y - dy
                        if (oy !in 0 until h) continue
                        for (x in 0 until nw) {
                            val ox = x - dx
                            if (ox in 0 until w) n[y * nw + x] = px[oy * w + ox]
                        }
                    }
                }
                l.with(tiles = io.github.inkpad.core.paint.tilesOf(n, nw, nh))
            }
        }
    }) {
        ui.busyText = null
        val o = out ?: return@background
        if (doc !== ui.doc || doc.layers !== layers) return@background
        ui.selection = null
        doc.setCanvas(w = nw, h = nh, layers = o)
        if (ui.symmetry.cx > nw || ui.symmetry.cy > nh) ui.symmetry = ui.symmetry.copy(cx = nw / 2.0, cy = nh / 2.0)
        ui.ruler = null
        ui.rulerOn = false
        ui.view?.fit()
    }
}

/** The recording played back. */
@Composable
private fun TimelapseDialog(ui: PaintUi) {
    val p = palette
    val frames = ui.doc.frames
    var at by remember { mutableIntStateOf(0) }
    var playing by remember { mutableStateOf(true) }
    var image by remember { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(playing) {
        while (playing && frames.isNotEmpty()) {
            // About 20 seconds for the whole of it, at most 30 frames a second.
            val step = maxOf(1, frames.size / 600)
            at = if (at + step >= frames.size) 0 else at + step
            delay(33)
        }
    }
    LaunchedEffect(at) {
        val f = frames.getOrNull(at) ?: return@LaunchedEffect
        image = withContext(Dispatchers.Default) {
            val b = f.source.read(0, f.size.toInt())
            android.graphics.BitmapFactory.decodeByteArray(b, 0, b.size)?.asImageBitmap()
        } ?: image
    }
    DialogCard({ ui.dialog = null }, width = 640) {
        Label(tr("缩时录像"), 18f, FontWeight.SemiBold)
        Box(Modifier.fillMaxWidth().aspectRatio(ui.doc.w.toFloat() / ui.doc.h).clip(RoundedCornerShape(8.dp)).background(Color(0xFF202020))) {
            image?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PillButton(onClick = { playing = !playing }) { PIcon(if (playing) "pause" else "play") }
            Box(Modifier.weight(1f)) { MiniSlider(at.toDouble(), 0.0, (frames.size - 1).coerceAtLeast(1).toDouble(), null) { playing = false; at = it.roundToInt() } }
            Label("${at + 1} / ${frames.size}", 12f, color = p.ink(0.6f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Spacer(Modifier.weight(1f))
            DialogButton(tr("导出视频"), enabled = frames.size > 1) { PaintExport.mp4(ui) }
            DialogButton(tr("关闭"), suggested = true) { ui.dialog = null }
        }
    }
}

/** The reference picture, floating over the painting: dragged by its bar, sized by its corner, tapped for a colour. */
@Composable
fun RefWindow(ui: PaintUi) {
    val p = palette
    val refs = ui.doc.refs
    val r = refs.getOrNull(ui.refIndex) ?: refs.firstOrNull() ?: return
    val bmp = remember(r.id) { refBitmap(r.data, 1400) } ?: return
    val img = remember(bmp) { bmp.asImageBitmap() }
    val d = LocalDensity.current
    var x by remember { mutableFloatStateOf(with(d) { 80.dp.toPx() }) }
    var y by remember { mutableFloatStateOf(with(d) { 150.dp.toPx() }) }
    var width by remember { mutableFloatStateOf(with(d) { 260.dp.toPx() }) }
    val aspect = bmp.width.toFloat() / bmp.height
    Column(
        Modifier.offset { IntOffset(x.roundToInt(), y.roundToInt()) }
            .width(with(d) { width.toDp() })
            .shadow(10.dp, RoundedCornerShape(12.dp)).background(p.popoverBg, RoundedCornerShape(12.dp)).clip(RoundedCornerShape(12.dp)),
    ) {
        Row(Modifier.fillMaxWidth().height(30.dp).pointerInputDrag { dx, dy -> x += dx; y += dy }.padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Label(tr("参考图") + if (refs.size > 1) " ${refs.indexOf(r) + 1}/${refs.size}" else "", 12f, color = p.ink(0.6f), modifier = Modifier.weight(1f))
            if (refs.size > 1) Label("›", 18f, modifier = Modifier.clickable { ui.refIndex = (refs.indexOf(r) + 1) % refs.size }.padding(horizontal = 8.dp))
            Label("×", 18f, modifier = Modifier.clickable { ui.showRef = false }.padding(horizontal = 4.dp))
        }
        Box(Modifier.fillMaxWidth().aspectRatio(aspect)) {
            Image(img, null, Modifier.fillMaxSize().pointerInput2 { tx, ty, w ->
                // A tap takes the colour under it.
                val px = (tx / w * bmp.width).toInt().coerceIn(0, bmp.width - 1)
                val py = (ty / w * bmp.width).toInt().coerceIn(0, bmp.height - 1)
                val c = bmp.getPixel(px, py)
                ui.setColor(doubleArrayOf(((c shr 16) and 255) / 255.0, ((c shr 8) and 255) / 255.0, (c and 255) / 255.0), remember = true)
            }, contentScale = ContentScale.FillBounds)
            Box(Modifier.align(Alignment.BottomEnd).size(26.dp).background(p.ink(0.25f), RoundedCornerShape(topStart = 10.dp))
                .pointerInputDrag { dx, _ -> width = (width + dx).coerceIn(with(d) { 120.dp.toPx() }, with(d) { 900.dp.toPx() }) })
        }
    }
}

private fun Modifier.pointerInputDrag(onDrag: (Float, Float) -> Unit) =
    this.pointerInput(Unit) { detectDragGestures { ch, amount -> ch.consume(); onDrag(amount.x, amount.y) } }

private fun Modifier.pointerInput2(onTap: (Float, Float, Float) -> Unit) =
    this.pointerInput(Unit) { detectTapGestures { o -> onTap(o.x, o.y, size.width.toFloat()) } }
