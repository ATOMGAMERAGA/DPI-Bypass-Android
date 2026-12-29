package net.atom.dpibypass.ui.nav

import android.graphics.Paint
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.lerp
import androidx.navigation.NavController
import androidx.navigation.compose.currentBackStackEntryAsState
import net.atom.dpibypass.ui.design.BackdropState
import net.atom.dpibypass.ui.design.LocalChrome
import net.atom.dpibypass.ui.design.LocalFrameTick
import net.atom.dpibypass.ui.design.LocalShellBackdrop
import net.atom.dpibypass.ui.design.PillLens
import net.atom.dpibypass.ui.design.PillRim
import net.atom.dpibypass.ui.design.PositionHolder
import net.atom.dpibypass.ui.design.focusRing
import net.atom.dpibypass.ui.design.frost
import net.atom.dpibypass.ui.design.rememberAnimationsEnabled
import net.atom.dpibypass.ui.design.rememberHaptics
import net.atom.dpibypass.ui.design.supportsBlur
import net.atom.dpibypass.ui.design.supportsLens
import net.atom.dpibypass.ui.theme.LocalIsDarkTheme
import net.atom.dpibypass.ui.theme.Motion
import kotlin.math.ceil
import kotlin.math.roundToInt

// Dock'un iki durağı: açık ve kaydırılınca toplanmış. Aradaki her değer yerleşim
// aşamasında okunur; geçiş boyunca tek bir yeniden kompozisyon olmaz.
private val BarHeight = 62.dp
private val CompactBarHeight = 50.dp
private val BarGutter = 16.dp
private val CompactBarGutter = 46.dp
private val BarMaxWidth = 440.dp
private val BarInset = 4.dp
private val IconSize = 25.dp

/** İkon ve etiketin çubuk ortasına uzaklığı. */
private val IconLift = 8.dp
private val LabelDrop = 15.dp

/** Dock'un toplandığı kaydırma eşiği. */
private val CompactThreshold = 56.dp

/** Kaldırılmış hap çubuktan bu kadar uzundur. */
private val PillGrow = 9.dp

/**
 * Yüzen sıvı cam (liquid glass) dock.
 *
 * Biçim ve hareket BitChord'un gezinme çubuğundan örnek alındı: altından geçen
 * içerik bulanıklaşır, kenarlarda bükülür ve renklerine ayrılır. Seçim hapı
 * dokununca camdan bir damla gibi kabarır, hedef sekmeye akar ve orada düzleşir;
 * parmakla tutulup kaydırılarak da sekme değiştirilir.
 *
 * Her sekmenin adı altında yazar. Aşağı kaydırınca adlar söner, dock toplanır.
 */
@Composable
fun LiquidDock(navController: NavController, modifier: Modifier = Modifier) {
    val backStack by navController.currentBackStackEntryAsState()
    val current = tabRouteFor(backStack?.destination?.route)
    val chrome = LocalChrome.current
    LiquidDockBar(
        selectedIndex = Dest.tabs.indexOfFirst { it.route == current }.coerceAtLeast(0),
        onSelect = { navController.selectTab(Dest.tabs[it], chrome) },
        modifier = modifier,
    )
}

@Composable
internal fun LiquidDockBar(selectedIndex: Int, onSelect: (Int) -> Unit, modifier: Modifier = Modifier) {
    val tabs = Dest.tabs
    val haptics = rememberHaptics()
    val chrome = LocalChrome.current
    val density = LocalDensity.current
    val animated = rememberAnimationsEnabled()

    val thresholdPx = with(density) { CompactThreshold.toPx() }
    // derivedStateOf: kaydırma her karede değişir ama SONUÇ yalnızca eşikte değişir.
    val compact by remember(chrome, thresholdPx) { derivedStateOf { chrome.scrollPx > thresholdPx } }
    val fold = animateFloatAsState(if (compact) 1f else 0f, Motion.effectsSlow(), label = "dockFold")

    val scope = rememberCoroutineScope()
    val pill = remember { PillMotion(scope, selectedIndex) }
    SideEffect { pill.reduceMotion = !animated }
    LaunchedEffect(selectedIndex) { pill.animateTo(selectedIndex) }

    val selected by rememberUpdatedState(selectedIndex)
    val select by rememberUpdatedState<(Int) -> Unit> { index ->
        pill.animateTo(index)
        if (index == selected) haptics.tick() else haptics.select()
        onSelect(index)
    }

    Row(
        modifier = modifier
            .layout { measurable, constraints ->
                val gutter = lerp(BarGutter.toPx(), CompactBarGutter.toPx(), fold.value)
                val width = (constraints.maxWidth - 2 * gutter).coerceAtMost(BarMaxWidth.toPx()).roundToInt()
                val height = lerp(BarHeight.toPx(), CompactBarHeight.toPx(), fold.value).roundToInt()
                val placeable = measurable.measure(Constraints.fixed(width, height))
                layout(width, height) { placeable.place(0, 0) }
            }
            .testTag("dock")
            .liquidBar(pill, tabs.size)
            .pointerInput(tabs.size) {
                var at = 0f
                var over = 0
                detectHorizontalDragGestures(
                    onDragStart = {
                        over = selected
                        at = over.toFloat()
                        pill.startDrag()
                    },
                    onDragCancel = { pill.release(selected) },
                    onDragEnd = {
                        pill.release(over)
                        if (over != selected) select(over)
                    },
                    onHorizontalDrag = { change, delta ->
                        change.consume()
                        at += delta / ((size.width - 2 * BarInset.toPx()) / tabs.size)
                        val clamped = at.coerceIn(0f, tabs.lastIndex.toFloat())
                        pill.dragTo(clamped)
                        if (clamped.roundToInt() != over) {
                            over = clamped.roundToInt()
                            haptics.tick()
                        }
                    },
                )
            }
            .selectableGroup()
            .padding(horizontal = BarInset),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val label = rememberLabelStyle(tabs)
        tabs.forEachIndexed { index, dest ->
            DockTab(
                dest = dest,
                selected = index == selectedIndex,
                fold = fold,
                labelStyle = label,
                onClick = { select(index) },
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
        }
    }
}

/**
 * Bütün etiketlerin ortak stili: en uzun ad, en dar telefonda ve büyük yazı
 * ayarında bile kırpılmadan sığacak boya iner. Hepsi aynı boyda kalır.
 */
@Composable
private fun rememberLabelStyle(tabs: List<Dest>): TextStyle {
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val screen = LocalConfiguration.current.screenWidthDp.dp
    val base = MaterialTheme.typography.labelSmall.copy(fontSize = 10.5.sp, letterSpacing = 0.1.sp, fontWeight = FontWeight.SemiBold)
    return remember(density, screen, base) {
        val bar = minOf(screen - BarGutter * 2, BarMaxWidth) - BarInset * 2
        val room = with(density) { (bar / tabs.size - 6.dp).toPx() }
        val widest = tabs.maxOf { measurer.measure(it.shortLabel, base, maxLines = 1, softWrap = false).size.width }
        base.copy(fontSize = base.fontSize * (room / widest).coerceAtMost(1f))
    }
}

@Composable
private fun DockTab(
    dest: Dest,
    selected: Boolean,
    fold: State<Float>,
    labelStyle: TextStyle,
    onClick: () -> Unit,
    modifier: Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val selection = animateFloatAsState(if (selected) 1f else 0f, Motion.spatialDefault(), label = "dockSelection")
    val press = animateFloatAsState(if (pressed) 1f else 0f, Motion.spatialFast(), label = "dockPress")
    val tint by animateColorAsState(
        if (selected) scheme.primary else scheme.onSurface.copy(alpha = 0.72f),
        Motion.effectsDefault(),
        label = "dockTint",
    )

    Box(
        modifier = modifier
            .focusRing(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .clearAndSetSemantics {
                contentDescription = dest.label
                role = Role.Tab
                this.selected = selected
                onClick { onClick(); true }
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.graphicsLayer {
                val scale = (1f + 0.08f * selection.value) * (1f - 0.10f * press.value)
                scaleX = scale
                scaleY = scale
                translationY = -IconLift.toPx() * (1f - fold.value)
            },
        ) {
            // Boş ikon seçim arttıkça söner, dolusu belirir.
            Icon(dest.icon, null, Modifier.size(IconSize).graphicsLayer { alpha = 1f - selection.value }, tint)
            Icon(dest.iconSelected, null, Modifier.size(IconSize).graphicsLayer { alpha = selection.value }, tint)
        }
        Text(
            text = dest.shortLabel,
            style = labelStyle,
            color = tint,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.graphicsLayer {
                alpha = (1f - fold.value * 1.8f).coerceIn(0f, 1f)
                translationY = LabelDrop.toPx() + fold.value * 6.dp.toPx()
            },
        )
    }
}

// ---------------------------------------------------------------------------
// Çizim. Dock'un tamamı TEK çizim düğümüdür: çubuk camı, düz hap, sekmeler ve
// havadaki hap sırayla buradan çizilir. Hapın her karesi yalnızca bu düğümü
// yeniler; yerleşim ve kompozisyon yerinde durur.
// ---------------------------------------------------------------------------

@Composable
private fun Modifier.liquidBar(pill: PillMotion, tabCount: Int): Modifier {
    val dark = LocalIsDarkTheme.current
    val surface = MaterialTheme.colorScheme.surface
    val shell = LocalShellBackdrop.current
    val tick = LocalFrameTick.current
    val chrome = LocalChrome.current
    val glass = rememberGraphicsLayer()
    val bar = rememberGraphicsLayer()
    val tabs = rememberGraphicsLayer()
    val lifted = rememberGraphicsLayer()
    val position = remember { PositionHolder() }
    val painter = remember(glass, bar, tabs, lifted) { LiquidBarPainter(glass, bar, tabs, lifted) }

    return this
        .onGloballyPositioned { position.value = it.positionInWindow() }
        .drawWithContent {
            // Arkadaki görüntü değişince çubuk da yenilensin (bkz. Glass.kt).
            tick.value
            chrome.scrollMark
            painter.draw(
                scope = this,
                pill = pill,
                tabCount = tabCount,
                shell = shell?.takeIf { it.hasContent },
                position = position.value,
                surface = surface,
                dark = dark,
            )
        }
}

private class LiquidBarPainter(
    private val glass: GraphicsLayer,
    private val bar: GraphicsLayer,
    private val tabs: GraphicsLayer,
    private val lifted: GraphicsLayer,
) {
    private val barPath = Path()
    private val pillPath = Path()
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    private var effectFor: Triple<Size, Float, Boolean>? = null

    // Gölgelendiriciler yalnızca destekleyen sürümlerde kurulur.
    private val lenses = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) Lenses() else null

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private class Lenses {
        val bar = PillLens()
        val pill = PillLens()
        val rim = PillRim()
    }

    fun draw(
        scope: ContentDrawScope,
        pill: PillMotion,
        tabCount: Int,
        shell: BackdropState?,
        position: Offset,
        surface: Color,
        dark: Boolean,
    ) = with(scope) {
        val live = supportsBlur && shell != null
        val inset = BarInset.toPx()
        val step = (size.width - 2 * inset) / tabCount
        pill.stepDp = step / density
        val fill = Color.White.copy(alpha = if (dark) 0.14f else 0.55f)

        barPath.pill(Rect(Offset.Zero, size))
        shadow(barPath, Rect(Offset.Zero, size), 24.dp.toPx(), 4.dp.toPx(), if (dark) 0.34f else 0.16f)

        // 1) Çubuğun camı.
        if (shell != null && live) recordGlass(shell, position, surface, dark)
        // Ölçüler kayıttan ÖNCE px'e çevrilir: kayıt bloğunda yoğunluk (density)
        // okumak Compose'da kendi kendini çağıran sonsuz bir döngüdür.
        val pad = GlassPadding.toPx()
        bar.record(IntSize(ceil(size.width).toInt(), ceil(size.height).toInt())) {
            clipPath(barPath) {
                if (live) translate(-pad, -pad) { drawLayer(glass) }
                // Bulanıklık yoksa cam yoğunlaşır; yoksa alttaki yazı keskin sızar.
                drawRect(surface.copy(alpha = if (!live) 0.96f else if (dark) 0.46f else 0.58f))
            }
        }
        drawLayer(bar)

        // 2) Hap ve sekmeler.
        val rest = Size(step, size.height - 2 * inset)
        val tall = size.height + PillGrow.toPx()
        val pillSize = pill.liveSize(rest, Size(step * tall / rest.height, tall))
        val center = Offset(inset + (pill.position + 0.5f) * step, size.height / 2)
        val rect = Rect(center - Offset(pillSize.width / 2, pillSize.height / 2), pillSize)
        pillPath.pill(rect)
        val flat = pill.isFlat
        if (flat) drawPath(pillPath, fill)

        val content = this
        tabs.record { content.drawContent() }
        drawLayer(tabs)
        rim(Rect(Offset.Zero, size), if (dark) 0.38f else 0.9f)

        // 3) Havadaki hap: altındaki her şeyi (sayfa, cam, sekmeler) büken damla.
        if (!flat) drawLifted(pill, rect, shell, position, fill)
    }

    private fun DrawScope.recordGlass(shell: BackdropState, position: Offset, surface: Color, dark: Boolean) {
        val pad = GlassPadding.toPx()
        val area = IntSize(ceil(size.width + 2 * pad).toInt(), ceil(size.height + 2 * pad).toInt())
        glass.record(area) {
            // Kaydın ekran dışına taşan payı camın kendi rengidir.
            drawRect(surface)
            translate(pad - position.x + shell.origin.x, pad - position.y + shell.origin.y) { drawLayer(shell.layer) }
        }
        val key = Triple(size, density, dark)
        if (effectFor == key || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        effectFor = key
        // Mercek yoksa içeriği tek başına bulanıklık dağıtmalı: yarıçap iki kat.
        val frost = frost((if (supportsLens) 8.dp else 16.dp).toPx(), if (dark) 1.6f else 1.5f)
        glass.renderEffect = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && lenses != null) {
            val lens = lenses.bar.effect(size, pad, 24.dp.toPx(), 24.dp.toPx(), depth = true)
            android.graphics.RenderEffect.createChainEffect(lens, frost).asComposeRenderEffect()
        } else {
            frost.asComposeRenderEffect()
        }
    }

    private fun DrawScope.drawLifted(pill: PillMotion, rect: Rect, shell: BackdropState?, position: Offset, fill: Color) {
        val glassy = lenses != null && shell != null
        // Kenar ışığı ve gölge, düzleşmenin yarısına gelmeden biter.
        val edge = pill.material * ((pill.glassPresence - 0.45f) / 0.55f).coerceIn(0f, 1f)
        shadow(pillPath, rect, 12.dp.toPx(), 2.dp.toPx(), 0.3f * edge)

        val pad = LiftedPadding.toPx()
        val area = IntSize(ceil(rect.width + 2 * pad).toInt(), ceil(rect.height + 2 * pad).toInt())
        lifted.record(area) {
            translate(pad - rect.left, pad - rect.top) {
                if (shell != null) {
                    translate(shell.origin.x - position.x, shell.origin.y - position.y) { drawLayer(shell.layer) }
                }
                drawLayer(bar)
            }
            // Mercek varken hap saydamdır; dolgu indikçe geri gelir. Sekmelerin
            // altında durur ki ikonlar matlaşmasın.
            drawRect(fill.copy(alpha = fill.alpha * if (glassy) 1f - pill.material else 1f))
            translate(pad - rect.left, pad - rect.top) { drawLayer(tabs) }
        }
        val height = 12.dp.toPx() * pill.glassPresence
        val amount = 14.dp.toPx() * pill.material
        lifted.renderEffect =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && lenses != null && glassy && height > 0.5f && amount > 0.1f) {
                lenses.pill.effect(rect.size, pad, height, amount, depth = false).asComposeRenderEffect()
            } else {
                null
            }
        clipPath(pillPath) { translate(rect.left - pad, rect.top - pad) { drawLayer(lifted) } }
        rim(rect, edge)
    }

    /** Biçimin yalnızca DIŞINA düşen gölge; cam saydam olduğu için içi boş kalmalı. */
    private fun DrawScope.shadow(path: Path, rect: Rect, radius: Float, dy: Float, alpha: Float) {
        if (alpha <= 0.01f || Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        shadowPaint.setShadowLayer(radius, 0f, dy, Color.Black.copy(alpha = alpha).toArgb())
        val r = rect.minDimension / 2
        drawIntoCanvas {
            val canvas = it.nativeCanvas
            canvas.save()
            canvas.clipOutPath(path.asAndroidPath())
            canvas.drawRoundRect(rect.left, rect.top, rect.right, rect.bottom, r, r, shadowPaint)
            canvas.restore()
        }
    }

    /** Kenara vuran ışık: camın kalınlığını gösteren ince parlak çizgi. */
    private fun DrawScope.rim(rect: Rect, alpha: Float) {
        if (alpha <= 0.01f) return
        val width = 1.dp.toPx()
        val r = rect.minDimension / 2
        rimPaint.strokeWidth = width
        rimPaint.color = Color.White.copy(alpha = 0.28f * alpha).toArgb()
        rimPaint.shader = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && lenses != null) {
            rimPaint.color = Color.White.copy(alpha = alpha).toArgb()
            rimPaint.shader = lenses.rim.shader(rect.size, Color.White.copy(alpha = 0.8f))
        }
        drawIntoCanvas {
            val canvas = it.nativeCanvas
            canvas.save()
            canvas.translate(rect.left, rect.top)
            val h = width / 2
            canvas.drawRoundRect(h, h, rect.width - h, rect.height - h, r - h, r - h, rimPaint)
            canvas.restore()
        }
    }

    private fun Path.pill(rect: Rect) {
        rewind()
        addRoundRect(RoundRect(rect, CornerRadius(rect.minDimension / 2)))
    }

    private companion object {
        /** Bulanıklığın ve merceğin yüzey dışından örneklediği pay. */
        val GlassPadding: Dp = 24.dp
        val LiftedPadding: Dp = 14.dp
    }
}
