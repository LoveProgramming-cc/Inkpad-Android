package io.github.inkpad.paint

import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.runtime.mutableStateOf
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import io.github.inkpad.AppModel
import io.github.inkpad.core.tr
import io.github.inkpad.ui.Label
import io.github.inkpad.ui.Linked
import io.github.inkpad.ui.PillButton
import io.github.inkpad.ui.Pill
import io.github.inkpad.ui.PillSeparator
import io.github.inkpad.ui.PopButton
import io.github.inkpad.ui.PopoverCard
import io.github.inkpad.ui.MenuList
import io.github.inkpad.ui.MenuItem
import io.github.inkpad.ui.DropDown
import io.github.inkpad.ui.StatusPill
import io.github.inkpad.ui.Icon
import io.github.inkpad.ui.LocalGlass
import io.github.inkpad.editor.Swatch
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.statusBarsPadding
import dev.chrisbanes.haze.hazeSource
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import io.github.inkpad.ui.palette
import kotlin.math.ln
import kotlin.math.exp

/** The painting screen, laid out as the notebook editor is: the blue header with the tools, the
 *  canvas under it, and the bars floating over the canvas (undo and redo, what the tool is set to). */
@Composable
fun PaintScreen(app: AppModel, session: PaintSession) {
    val ui = remember(session) { PaintUi(app, session) }
    session.tick.intValue
    ui.brushTick
    val p = palette
    ui.dark = p.dark
    // The system bars step aside as in a notebook: leaving takes a second swipe from the edge.
    if (app.settings["immersive"] != false) io.github.inkpad.editor.ImmersiveWhileEditing()
    androidx.activity.compose.BackHandler {
        if (ui.picking != null) ui.picking = null
        else if (ui.panel != null) ui.panel = null
        else if (ui.transformActive) ui.view?.cancelTransform()
        else {
            session.finishStroke()
            app.closePaint()
        }
    }
    Box(Modifier.fillMaxSize().background(p.canvasBg)) {
        Column(Modifier.fillMaxSize()) {
            if (!ui.fullscreen) PaintHeader(ui)
            val glass = dev.chrisbanes.haze.rememberHazeState()
            Box(Modifier.fillMaxSize()) {
                AndroidView(
                    factory = { ctx -> PaintView(ctx, ui).also { v -> session.view = v; ui.view = v } },
                    modifier = Modifier.fillMaxSize().clipToBounds().hazeSource(glass),
                )
                androidx.compose.runtime.CompositionLocalProvider(LocalGlass provides glass) {
                    if (!ui.fullscreen) {
                        Row(Modifier.fillMaxWidth().padding(start = 10.dp, end = 10.dp, top = 10.dp), verticalAlignment = Alignment.Top) {
                            Pill {
                                PillButton(enabled = ui.doc.canUndo, onClick = { ui.view?.finishStroke(); ui.doc.undo() }) { Icon("undo", p.ink(if (ui.doc.canUndo) 1f else 0.35f)) }
                                PillButton(enabled = ui.doc.canRedo, onClick = { ui.doc.redo() }) { Icon("redo", p.ink(if (ui.doc.canRedo) 1f else 0.35f)) }
                            }
                            Box(Modifier.weight(1f), contentAlignment = Alignment.TopCenter) { OptionsPill(ui) }
                            Spacer(Modifier.width(90.dp))
                        }
                        if (ui.selection != null && !ui.transformActive) PlacedSelectionBar(ui)
                        if (ui.picking != null) Pill(Modifier.align(Alignment.TopCenter).padding(top = 56.dp)) {
                            Icon("pipette", size = 18.dp)
                            Label(tr("点按画面上的颜色"), 14f, modifier = Modifier.padding(horizontal = 8.dp))
                            PillButton(wide = true, onClick = { ui.picking = null }) { Label(tr("取消"), 14f) }
                        }
                        ui.panel?.let { panel ->
                            val at = when (panel) {
                                "brush", "color" -> Modifier.align(Alignment.TopCenter).padding(top = 52.dp)
                                else -> Modifier.align(Alignment.TopEnd).padding(top = 2.dp, end = 2.dp)
                            }
                            Box(at) { PanelCard(ui, panel) }
                        }
                    } else {
                        Pill(Modifier.align(Alignment.TopStart).padding(10.dp)) {
                            PillButton(onClick = { ui.fullscreen = false }) { PIcon("expand") }
                        }
                    }
                }
            }
        }
        if (ui.showRef && ui.doc.refs.isNotEmpty()) RefWindow(ui)
        ui.busyText?.let { t -> Box(Modifier.align(Alignment.Center)) { StatusPill(t) } }
        ui.dialog?.let { d -> PaintDialogs(ui, d) }
    }
}

/** A button of the blue header: white, and white behind a blue icon when it is on (as the editor's). */
@Composable
private fun HeaderButton(checked: Boolean = false, onClick: () -> Unit, content: @Composable () -> Unit) {
    Box(
        Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (checked) Color.White else Color.Transparent)
            .clickable(onClick = onClick)
            .height(34.dp)
            .widthIn(min = 38.dp)
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center,
    ) { content() }
}

@Composable
private fun HeaderIcon(icon: String, on: Boolean = false, onClick: () -> Unit) {
    val p = palette
    HeaderButton(on, onClick) { PIcon(icon, if (on) p.headerInk else Color.White) }
}

/** The header: home, the painting's name and its menu, the tools, then layers, adjustments,
 *  export and the rest. */
@Composable
private fun PaintHeader(ui: PaintUi) {
    val p = palette
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val compact = maxWidth < 900.dp
        Column(Modifier.fillMaxWidth().background(p.header).statusBarsPadding()) {
            Row(Modifier.fillMaxWidth().height(46.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                HeaderButton(onClick = { ui.session.finishStroke(); ui.app.closePaint() }) { Icon("home", Color.White) }
                PopButton({ open ->
                    HeaderButton(onClick = open) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Label(ui.session.title, 16.5f, FontWeight.SemiBold, Color.White, maxLines = 1, modifier = Modifier.widthIn(max = if (compact) 130.dp else 220.dp))
                            Icon("chevron", Color.White, 14.dp)
                        }
                    }
                }) { close ->
                    MenuList(listOf(
                        MenuItem(tr("重命名…"), "rename") { ui.dialog = "rename_painting" },
                        MenuItem(tr("画布大小…"), "fit_all") { ui.dialog = "canvas" },
                        null,
                        MenuItem(tr("立即保存"), "check_circle") {
                            ui.session.save(wait = true)
                            ui.app.show(tr("已保存"))
                        },
                    ), close)
                }
                Box(Modifier.padding(horizontal = 6.dp).width(1.dp).height(22.dp).background(Color.White.copy(alpha = 0.28f)))
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    if (!compact) Box(Modifier.horizontalScroll(rememberScrollState())) { ToolGroup(ui) }
                }
                HeaderIcon("symmetry", ui.symmetryOn || ui.panel == "symmetry") { toggle(ui, "symmetry") }
                HeaderIcon("ruler", ui.rulerOn || ui.panel == "ruler") { toggle(ui, "ruler") }
                HeaderIcon("image", ui.showRef || ui.panel == "ref") { toggle(ui, "ref") }
                Box(Modifier.padding(horizontal = 6.dp).width(1.dp).height(22.dp).background(Color.White.copy(alpha = 0.28f)))
                HeaderIcon("layers", ui.panel == "layers") { toggle(ui, "layers") }
                HeaderIcon("adjust", ui.panel == "adjust") { toggle(ui, "adjust") }
                PopButton({ open -> HeaderButton(onClick = open) { Icon("share", Color.White) } }) { close ->
                    MenuList(listOf(
                        MenuItem(tr("导出为 PNG"), "image") { PaintExport.png(ui) },
                        MenuItem(tr("导出为 JPG"), "image") { PaintExport.jpg(ui) },
                        MenuItem(tr("导出为 PSD（保留图层）"), "duplicate") { PaintExport.psd(ui) },
                        null,
                        MenuItem(tr("导出缩时视频"), "camera", enabled = ui.doc.frames.size >= 2) { PaintExport.mp4(ui) },
                    ), close)
                }
                HeaderIcon("more", ui.panel == "more") { toggle(ui, "more") }
            }
            if (compact) {
                Box(Modifier.fillMaxWidth().height(44.dp).padding(bottom = 4.dp).horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp)) { ToolGroup(ui) }
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(Color.Black.copy(alpha = 0.18f)))
        }
    }
}

/** The tools, in the header's tinted group as the editor's are. */
@Composable
private fun ToolGroup(ui: PaintUi) {
    Row(Modifier.background(Color.White.copy(alpha = 0.10f), RoundedCornerShape(13.dp)).padding(3.dp), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        for ((t, _) in PAINT_TOOLS) HeaderIcon(toolIcon(t), ui.tool == t) { pickTool(ui, t) }
    }
}

private fun toggle(ui: PaintUi, panel: String) {
    ui.panel = if (ui.panel == panel) null else panel
    if (ui.panel != "symmetry" && ui.editingGuide == "symmetry") ui.editingGuide = null
    if (ui.panel != "ruler" && ui.editingGuide == "ruler") ui.editingGuide = null
    if (panel != "adjust") ui.view?.preview(0, null)
}

private fun pickTool(ui: PaintUi, t: String) {
    // A brush tool tapped again opens its brushes.
    if (ui.tool == t && (t == "paint" || t == "smudge" || t == "erase" || t == "blur")) {
        toggle(ui, "brush")
        return
    }
    if (ui.transformActive && t != "transform") ui.view?.applyTransform()
    ui.tool = t
    if (ui.panel == "brush") ui.panel = null
    if (t == "transform") ui.view?.startTransform()
}

@Composable
private fun Note(text: String) {
    Label(text, 13f, color = palette.ink(0.7f), maxLines = 1, modifier = Modifier.padding(horizontal = 8.dp).widthIn(max = 420.dp))
}

/** A label and a short slider, inside the options pill. */
@Composable
private fun PillSlider(label: String, value: Double, low: Double, high: Double, shown: String, width: Int = 110, onChange: (Double) -> Unit) {
    Label(label, 13f, color = palette.ink(0.75f), maxLines = 1, modifier = Modifier.padding(start = 6.dp, end = 4.dp))
    MiniSlider(value, low, high, width, onChange)
    Label(shown, 13f, color = palette.ink(0.55f), maxLines = 1, modifier = Modifier.widthIn(min = 40.dp).padding(start = 6.dp, end = 2.dp))
}

/** The pill over the canvas with what the tool in hand is set to (as the editor's options pill). */
@Composable
private fun OptionsPill(ui: PaintUi) {
    val p = palette
    ui.session.tick.intValue
    ui.brushTick
    val b = ui.brush()
    Pill(Modifier.horizontalScroll(rememberScrollState())) {
        if (ui.isBrushTool) {
            PillButton(tint = p.accent, wide = true, onClick = { toggle(ui, "brush") }) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    PIcon(toolIcon(ui.tool))
                    Label(b.label, 14f, maxLines = 1)
                    Icon("chevron", size = 14.dp)
                }
            }
            PillSeparator()
            SizeSlots(ui)
            if (b.id != io.github.inkpad.core.paint.Brush.STROKE_ERASER) {
                PillSeparator()
                PillSlider(tr("不透明度"), b.opacity, 0.01, 1.0, "${(b.opacity * 100).toInt()}%", 90) { v -> ui.changeBrush { it.copy(opacity = v) } }
            }
            if (ui.tool == "paint") {
                PillSeparator()
                ColorSlots(ui)
            }
            return@Pill
        }
        when (ui.tool) {
            "fill" -> {
                PillSlider(tr("容差"), ui.fillTolerance, 0.0, 0.6, "${(ui.fillTolerance * 100).toInt()}%", 70) { ui.setOption("paint_fill_tol", it) }
                PillSlider(tr("闭合间隙"), ui.fillGap.toDouble(), 0.0, 20.0, "${ui.fillGap} px", 64) { ui.setOption("paint_fill_gap", it.toInt()) }
                PillSlider(tr("扩展"), ui.fillExpand.toDouble(), 0.0, 8.0, "${ui.fillExpand} px", 54) { ui.setOption("paint_fill_expand", it.toInt()) }
                PillSeparator()
                DropDown(listOf(tr("参考所有图层"), tr("仅当前图层")), if (ui.fillAll) 0 else 1) { ui.setOption("paint_fill_all", it == 0) }
                DropDown(listOf(tr("连续"), tr("全部同色")), if (ui.fillContiguous) 0 else 1) { ui.setOption("paint_fill_contiguous", it == 0) }
                PillSeparator()
                ColorSlots(ui)
            }
            "lassofill" -> {
                Note(tr("圈出一块区域，松开笔即用当前颜色填满"))
                PillSeparator()
                ColorSlots(ui)
            }
            "select" -> {
                for ((m, icon) in listOf("thing" to "thing", "lasso" to "lasso", "rect" to "lasso_rect", "ellipse" to "shape_ellipse", "wand" to "wand")) {
                    PillButton(checked = ui.selectMode == m, onClick = { ui.selectMode = m }) { PIcon(icon) }
                }
                PillSeparator()
                DropDown(listOf(tr("新选区"), tr("加选"), tr("减选")), listOf("replace", "add", "subtract").indexOf(ui.selectCombine).coerceAtLeast(0)) {
                    ui.selectCombine = listOf("replace", "add", "subtract")[it]
                }
                if (ui.selectMode == "wand") PillSlider(tr("容差"), ui.wandTolerance, 0.0, 0.6, "${(ui.wandTolerance * 100).toInt()}%", 80) { ui.wandTolerance = it }
                PillSeparator()
                Note(tr(when (ui.selectMode) {
                    "thing" -> "用笔点一下画好的东西，整个选中"
                    "lasso" -> "用笔圈出要选的部分"
                    "rect" -> "用笔拖出一个矩形"
                    "ellipse" -> "用笔拖出一个椭圆"
                    else -> "用笔点一下，选中颜色相近的一片"
                }))
                if (ui.selection == null) {
                    PillButton(wide = true, onClick = { ui.selection = io.github.inkpad.core.paint.Selection.all(ui.doc.w, ui.doc.h) }) { Label(tr("全选"), 14f) }
                }
            }
            "transform" -> {
                for ((m, icon, label) in listOf(Triple("free", "move", "移动缩放旋转"), Triple("distort", "distort", "透视扭曲"))) {
                    PillButton(checked = ui.transformMode == m, wide = true, onClick = { ui.transformMode = m }) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) { PIcon(icon, size = 18.dp); Label(tr(label), 14f) }
                    }
                }
                PillSeparator()
                Note(tr(if (ui.transformMode == "distort") "拖四个角，各自移动（做透视、贴合）" else "拖内容移动 · 拖角缩放 · 拖圆点旋转"))
                PillSeparator()
                PillButton(onClick = { ui.view?.flipLifted(true) }) { PIcon("flip") }
                PillButton(onClick = { ui.view?.flipLifted(false) }) { PIcon("flip", modifier = Modifier.graphicsLayer { rotationZ = 90f }) }
                PillButton(onClick = { ui.view?.rotateLifted(90.0) }) { Icon("rotate_cw") }
                PillSeparator()
                PillButton(wide = true, onClick = { ui.view?.deleteSelected(); ui.tool = "select" }) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        PIcon("trash", p.danger, 18.dp); Label(tr("删除"), 14f, color = p.danger)
                    }
                }
                PillSeparator()
                PillButton(wide = true, onClick = { ui.view?.cancelTransform(); ui.tool = "paint" }) { Label(tr("取消"), 14f) }
                PillButton(tint = p.accent, wide = true, onClick = { ui.view?.applyTransform(); ui.tool = "paint" }) { Label(tr("完成"), 14f, FontWeight.SemiBold) }
            }
            "liquify" -> {
                for ((m, label) in io.github.inkpad.core.paint.Liquify.MODES) {
                    PillButton(checked = ui.liquifyMode == m, wide = true, onClick = { ui.liquifyMode = m }) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) { PIcon("liq_$m", size = 18.dp); Label(tr(label), 14f) }
                    }
                }
                PillSeparator()
                PillSlider(tr("大小"), ln(ui.liquifySize) / ln(1000.0), 0.0, 1.0, "${ui.liquifySize.toInt()} px", 100) { f -> ui.liquifySize = exp(f * ln(1000.0)).coerceIn(1.0, 1000.0) }
                PillSlider(tr("强度"), ui.liquifyStrength, 0.05, 1.0, "${(ui.liquifyStrength * 100).toInt()}%", 90) { ui.liquifyStrength = it }
            }
        }
    }
}

@Composable
fun SmallButton(text: String, enabled: Boolean = true, accent: Boolean = false, onClick: () -> Unit) {
    val p = palette
    Box(
        Modifier.height(34.dp).clip(RoundedCornerShape(17.dp)).background(if (accent) p.accent else p.ink(0.07f))
            .clickable(enabled = enabled, onClick = onClick).padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) { Label(text, 13f, if (accent) FontWeight.SemiBold else FontWeight.Normal, color = if (accent) Color.White else p.ink(if (enabled) 0.9f else 0.35f), maxLines = 1) }
}

/** A short horizontal slider for the tool strip and the panels. */
@Composable
fun MiniSlider(value: Double, low: Double, high: Double, widthDp: Int? = null, onChange: (Double) -> Unit) {
    val p = palette
    var width by remember { mutableIntStateOf(1) }
    val frac = ((value - low) / (high - low)).coerceIn(0.0, 1.0).toFloat()
    Box(
        (if (widthDp != null) Modifier.width(widthDp.dp) else Modifier.fillMaxWidth())
            .height(30.dp)
            .onGloballyPositioned { width = it.size.width }
            .pointerInput(low, high) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    onChange(low + (high - low) * (down.position.x / width).coerceIn(0f, 1f))
                    while (true) {
                        val e = awaitPointerEvent()
                        val c = e.changes.firstOrNull() ?: break
                        if (!c.pressed) break
                        onChange(low + (high - low) * (c.position.x / width).coerceIn(0f, 1f))
                        c.consume()
                    }
                }
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(Modifier.fillMaxWidth().height(4.dp).background(p.ink(0.15f), CircleShape))
        Box(Modifier.fillMaxWidth(frac).height(4.dp).background(p.accent, CircleShape))
        val px = with(LocalDensity.current) { (width * frac).toDp() - 10.dp }
        Box(Modifier.offset(x = px).size(20.dp).background(Color.White, CircleShape).border(1.dp, p.ink(0.2f), CircleShape))
    }
}

/** A floating panel by the bar's right end. */
@Composable
private fun PanelCard(ui: PaintUi, panel: String) {
    val p = palette
    // The editor's popover card, so that the panels look as its panels do.
    PopoverCard {
      Column(
        Modifier.width(if (panel == "layers" || panel == "color") 320.dp else 340.dp).padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        when (panel) {
            "brush" -> BrushPanel(ui)
            "color" -> ColorPanel(ui)
            "layers" -> LayersPanel(ui)
            "adjust" -> AdjustPanel(ui)
            "symmetry" -> SymmetryPanel(ui)
            "ruler" -> RulerPanel(ui)
            "ref" -> RefPanel(ui)
            "more" -> MorePanel(ui)
        }
      }
    }
}

/** The selection's bar, just under the selection (over it when there is no room below), kept on the screen. */
@Composable
private fun PlacedSelectionBar(ui: PaintUi) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val d = androidx.compose.ui.platform.LocalDensity.current
        val maxW = with(d) { maxWidth.toPx() }; val maxH = with(d) { maxHeight.toPx() }
        var size by remember { mutableStateOf(androidx.compose.ui.unit.IntSize(0, 0)) }
        val box = ui.selectionBox
        val gap = with(d) { 12.dp.toPx() }
        val margin = with(d) { 10.dp.toPx() }
        val bw = size.width.toFloat(); val bh = size.height.toFloat()
        var x = (box?.centerX() ?: (maxW / 2)) - bw / 2
        x = x.coerceIn(margin, maxOf(margin, maxW - bw - margin))
        var y = (box?.bottom ?: maxH) + gap
        if (box == null || y + bh > maxH - margin) {
            y = (box?.top ?: maxH) - bh - gap
            if (y < with(d) { 60.dp.toPx() }) y = maxH - bh - with(d) { 18.dp.toPx() }
        }
        Box(Modifier.offset { androidx.compose.ui.unit.IntOffset(x.toInt(), y.toInt()) }
            .onSizeChanged { size = it }
            .graphicsLayer { alpha = if (size.width == 0) 0f else 1f }) { SelectionBar(ui) }
    }
}

/** Three sizes for the brush in hand, as the notebook pen's three widths: tap one to use it, tap it again to set it. */
@Composable
private fun SizeSlots(ui: PaintUi) {
    ui.brushTick
    val sizes = ui.sizes()
    val cur = ui.sizeSlot()
    sizes.forEachIndexed { i, v ->
        val look = (1.0 + 6.5 * ln(v.coerceAtLeast(1.0)) / ln(300.0)).coerceIn(1.0, 7.5)
        if (i == cur) {
            PopButton({ open -> PillButton(checked = true, onClick = open) { io.github.inkpad.editor.WeightGlyph(look) } }) { SizePanel(ui) }
        } else {
            PillButton(onClick = { ui.chooseSize(i) }) { io.github.inkpad.editor.WeightGlyph(look) }
        }
    }
}

@Composable
private fun SizePanel(ui: PaintUi) {
    ui.brushTick
    val v = ui.brush().size
    Column(Modifier.width(300.dp).padding(horizontal = 8.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Label(tr("大小"), 18f, FontWeight.Bold)
        Row(verticalAlignment = Alignment.CenterVertically) {
            PillButton(onClick = { ui.setSize((v - if (v > 20) 2.0 else 1.0).coerceIn(1.0, 1000.0)) }) { Icon("minus", size = 16.dp) }
            Box(Modifier.weight(1f)) {
                MiniSlider(ln(v) / ln(1000.0), 0.0, 1.0) { f -> ui.setSize(Math.round(exp(f * ln(1000.0))).toDouble().coerceIn(1.0, 1000.0)) }
            }
            PillButton(onClick = { ui.setSize((v + if (v >= 20) 2.0 else 1.0).coerceIn(1.0, 1000.0)) }) { Icon("plus", size = 16.dp) }
        }
        Label("${v.toInt()} px", 13f, color = palette.ink(0.6f), modifier = Modifier.align(Alignment.End))
    }
}

/** The colours in hand, as the notebook pen's: tap one to use it, tap it again to change it, + adds one. */
@Composable
private fun ColorSlots(ui: PaintUi) {
    ui.colorSlots.forEachIndexed { i, c ->
        if (i == ui.colorSlot) {
            PopButton({ open -> PillButton(round = true, checked = true, onClick = open) { Swatch(c, selected = true) } }) { close -> PaintPalette(ui, add = false, close) }
        } else {
            PillButton(round = true, onClick = { ui.chooseSlot(i) }) { Swatch(c) }
        }
    }
    if (ui.colorSlots.size < 9) {
        PopButton({ open -> PillButton(round = true, onClick = open) { Icon("plus", size = 16.dp) } }) { close -> PaintPalette(ui, add = true, close) }
    }
}

/** The notebook's colour panel for the painting: its palette, a colour of one's own, the colours lately used and the eyedropper. */
@Composable
private fun PaintPalette(ui: PaintUi, add: Boolean, close: () -> Unit) {
    val p = palette
    val current = if (add) null else ui.color
    var custom by remember { mutableStateOf(false) }
    fun choose(c: DoubleArray) {
        if (add) ui.addSlot(c) else ui.setColor(c)
        close()
    }
    Column(Modifier.width(if (custom) 320.dp else 240.dp)) {
        Label(if (add) tr("添加颜色") else tr("颜色"), 18f, FontWeight.Bold, modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp))
        val all = io.github.inkpad.editor.PALETTE.map { Pair(it, false) } + listOf(Pair(doubleArrayOf(), true))
        for (row in all.chunked(5)) {
            Row(Modifier.padding(horizontal = 4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                for ((c, wheel) in row) {
                    val near = current != null && !wheel && (0..2).all { kotlin.math.abs(c[it] - current[it]) < 0.02 }
                    Box(Modifier.size(40.dp).clip(CircleShape).background(if (near) p.ink(0.12f) else Color.Transparent).clickable {
                        if (wheel) custom = true else choose(c)
                    }, contentAlignment = Alignment.Center) { if (wheel) io.github.inkpad.editor.WheelGlyph() else Swatch(c, size = 26) }
                }
            }
        }
        if (custom) {
            io.github.inkpad.editor.CustomColor(current ?: doubleArrayOf(0.0, 0.0, 0.0), close, { then -> ui.picking = then }) { choose(it) }
        } else {
            if (ui.recent.isNotEmpty()) {
                Label(tr("最近使用"), 13f, color = p.ink(0.6f), modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
                Row(Modifier.padding(horizontal = 4.dp).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (c in ui.recent.take(10)) {
                        Box(Modifier.size(34.dp).clip(CircleShape).clickable { choose(c) }, contentAlignment = Alignment.Center) { Swatch(c, size = 24) }
                    }
                }
            }
            Box(Modifier.padding(vertical = 4.dp).fillMaxWidth().height(1.dp).background(p.ink(0.1f)))
            MenuList(listOfNotNull(
                MenuItem(tr("从画面取色"), "pipette") { ui.picking = { c -> if (add) ui.addSlot(c) else ui.setColor(c, remember = true) } },
                if (!add && ui.colorSlots.size > 1) MenuItem(tr("删除此颜色"), danger = true) { ui.removeSlot() } else null,
            ), close)
        }
    }
}

/** What can be done with a selection, beside it while there is one. */
@Composable
private fun SelectionBar(ui: PaintUi) {
    val p = palette
    Pill {
        PillButton(wide = true, onClick = { ui.view?.deleteSelected() }) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                PIcon("trash", p.danger, 18.dp); Label(tr("删除"), 14f, FontWeight.SemiBold, color = p.danger)
            }
        }
        PillSeparator()
        PillButton(wide = true, onClick = { ui.selection = ui.selection?.invert()?.takeIf { !it.empty } }) { Label(tr("反选"), 14f) }
        PillButton(wide = true, onClick = { fillSelected(ui) }) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Swatch(ui.color, size = 16); Label(tr("填充"), 14f)
            }
        }
        PillButton(wide = true, onClick = { copyToLayer(ui) }) { Label(tr("复制到新图层"), 14f) }
        PillButton(wide = true, onClick = { copyToLayer(ui, cut = true) }) { Label(tr("剪切到新图层"), 14f) }
        PillSeparator()
        PillButton(wide = true, onClick = { pickTool(ui, "transform") }) { Label(tr("变换"), 14f) }
        PillButton(wide = true, onClick = { toggle(ui, "adjust") }) { Label(tr("调整"), 14f) }
        PillSeparator()
        PillButton(wide = true, onClick = { ui.selection = null }) { Label(tr("取消选择"), 14f, color = p.ink(0.7f)) }
    }
}

/** The selection filled with the colour in hand, on the layer painted on. */
fun fillSelected(ui: PaintUi) {
    val sel = ui.selection ?: return
    val idx = ui.layerIndex
    val l = ui.doc.layers[idx]
    if (l.locked) { ui.app.show(tr("图层已锁定")); return }
    val c = ui.color
    val px = io.github.inkpad.core.paint.argb((c[0] * 255 + 0.5).toInt(), (c[1] * 255 + 0.5).toInt(), (c[2] * 255 + 0.5).toInt())
    val tiles = io.github.inkpad.core.paint.Filters.apply(l.tiles, ui.doc.w, ui.doc.h, sel) { IntArray(it.size) { px } }
    ui.doc.setLayers(ui.doc.layers.mapIndexed { i, it -> if (i == idx) it.with(tiles = tiles) else it })
    ui.rememberColor(c)
}

/** What is selected on the layer, as a new layer above it (taken off the layer, with [cut]). */
fun copyToLayer(ui: PaintUi, cut: Boolean = false) {
    val sel = ui.selection ?: return
    val doc = ui.doc
    val idx = ui.layerIndex
    val l = doc.layers[idx]
    val w = doc.w; val h = doc.h
    if (cut && l.locked) { ui.app.show(tr("图层已锁定")); return }
    val (px, rest) = ui.view?.cutOut(l, sel) ?: return
    val above = doc.layers.getOrNull(idx + 1)
    val nl = io.github.inkpad.core.paint.Layer(name = l.name + " " + tr("副本"), z = doc.zBetween(l, above), tiles = io.github.inkpad.core.paint.tilesOf(px, w, h))
    val list = doc.layers.toMutableList().apply { add(idx + 1, nl) }
    if (cut) list[idx] = l.with(tiles = rest)
    doc.setLayers(list)
    ui.layerLid = nl.lid
}

