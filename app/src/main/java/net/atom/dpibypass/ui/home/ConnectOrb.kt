package net.atom.dpibypass.ui.home

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.withInfiniteAnimationFrameMillis
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import net.atom.dpibypass.data.ConnectionState
import net.atom.dpibypass.ui.design.GlassLevel
import net.atom.dpibypass.ui.design.GlassSurface
import net.atom.dpibypass.ui.design.connectionColor
import net.atom.dpibypass.ui.design.connectionIcon
import net.atom.dpibypass.ui.design.connectionLabel
import net.atom.dpibypass.ui.design.pressScale
import net.atom.dpibypass.ui.design.rememberAnimationsEnabled
import net.atom.dpibypass.ui.design.rememberHaptics
import net.atom.dpibypass.ui.theme.Motion
import net.atom.dpibypass.ui.theme.NumericMedium

// ---------------------------------------------------------------------------
// Kahraman (hero) bileşen: bağlan/kes dairesi.
//
// Bu ekranın tek amacı vardır: kullanıcı uygulamayı açtığında BİR saniyeden kısa
// sürede "bağlı mıyım, değil miyim" sorusunun cevabını almalı ve tek dokunuşla
// durumu değiştirebilmeli. Bu yüzden daire ekranın en büyük, en parlak, en
// kolay vurulan hedefidir (yaklaşık 264dp — başparmak için fazlasıyla geniş).
//
// Katmanlar (alttan üste):
//   1. Nefes alan dış ışıma — durumun rengi, çevresel görüşle bile fark edilir.
//   2. Bağlanma dalgaları — bağlandığı ANDA dışa doğru yayılan üç halka.
//   3. Sabit iz halkası — dairenin sınırını her durumda belli eder.
//   4. Durum halkası — bağlanınca kendini çizen tam halka, çalışırken hızlı dönen
//      yay (belirsiz ilerleme), hatada kırmızı tam halka.
//   5. İç yüzey — buzlu cam; bağlıyken üstüne dolu gradyan AKARAK biner.
//   6. İçerik — ikon + eylem sözcüğü + canlı süre.
//
// Durumlar arası geçişte hiçbir katman "kesmez"; hepsi kendi yayıyla akar.
// ---------------------------------------------------------------------------

private val ORB_SIZE = 264.dp
private val RING_INSET = 22.dp
private const val RING_DRAW_MS = 1100
private const val WAVES_MS = 1700
private const val WAVES = 3
private const val WAVE_GAP = 0.35f
private const val BREATH_STEPS = 36

@Composable
fun ConnectOrb(
    state: ConnectionState,
    uptimeText: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val haptics = rememberHaptics()
    val animated = rememberAnimationsEnabled()
    val interaction = remember { MutableInteractionSource() }

    val busy = state == ConnectionState.Connecting || state == ConnectionState.Testing
    val connected = state == ConnectionState.Connected
    val failed = state == ConnectionState.Failed

    val target = connectionColor(state)
    val accent by animateColorAsState(
        targetValue = target,
        animationSpec = Motion.effectsSlow(),
        label = "orbAccent",
    )

    // Nefes: ışıma yoğunluğu yavaşça artıp azalır. Bağlıyken daha canlı, boştayken
    // neredeyse durgun — uygulama "yaşıyor" ama dikkat çalmıyor. Saniyede ~15 adımla
    // değişir (zemin gibi): göz ayırt etmez, adımlar arasında hiç kare istenmez.
    var breath by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(animated) {
        var step = 0
        while (animated) {
            withInfiniteAnimationFrameMillis { }
            step = (step + 1) % (2 * BREATH_STEPS)
            val t = (if (step <= BREATH_STEPS) step else 2 * BREATH_STEPS - step) / BREATH_STEPS.toFloat()
            breath = FastOutSlowInEasing.transform(t)
            delay(Motion.BREATH_MS / BREATH_STEPS - 16L)
        }
    }

    // Halka doluluğu duruma göre yay ile değişir: yay 0 → 360 arasında akar,
    // "birden belirdi" hissi olmaz.
    val ringSweep = animateFloatAsState(
        targetValue = when {
            connected || failed -> 360f
            busy -> 110f
            else -> 0f
        },
        animationSpec = Motion.spatialSlow(),
        label = "orbSweep",
    )

    // Dönecek bir yay yokken (bağlı değilken) saat de çalışmaz; kapanan halka ise
    // kaybolana dek dönmeyi sürdürür.
    val ringVisible by remember { derivedStateOf { ringSweep.value > 0.5f } }
    val transition = rememberInfiniteTransition(label = "orb")
    val spin = if (animated && (busy || connected || failed || ringVisible)) {
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(
                tween(if (busy) Motion.SWEEP_MS else 14_000, easing = LinearEasing),
            ),
            label = "orbSpin",
        )
    } else {
        remember { mutableFloatStateOf(0f) }
    }

    // İç yüzeyin dolması: cam → dolu gradyan geçişi tek bir yayla sürülür.
    val fill = animateFloatAsState(
        targetValue = if (connected) 1f else 0f,
        animationSpec = Motion.spatialSlow(),
        label = "orbFill",
    )

    // Bağlanma dalgası: yalnızca BAĞLANDIĞI anda bir kez dışa açılır. Sürekli
    // tekrarlayan bir "pulse" dikkat çalardı; tek seferlik dalga olayı işaretler.
    // Aynı anda halka tepeden başlayıp kendini çizer. Ekran zaten bağlıyken
    // açıldıysa olay yoktur; ikisi de bitmiş hâliyle gelir.
    val ripple = remember { Animatable(1f) }
    val drawn = remember { Animatable(if (connected) 1f else 0f) }
    LaunchedEffect(connected) {
        when {
            !connected -> drawn.snapTo(0f)
            drawn.value == 1f -> Unit
            !animated -> drawn.snapTo(1f)
            else -> {
                launch {
                    delay(RING_DRAW_MS / 2L)
                    ripple.snapTo(0f)
                    ripple.animateTo(1f, tween(WAVES_MS, easing = LinearEasing))
                }
                drawn.animateTo(1f, tween(RING_DRAW_MS, easing = Motion.Emphasized))
            }
        }
    }

    val contentColor by animateColorAsState(
        targetValue = when {
            connected -> Color.White
            failed -> target
            else -> scheme.onSurface
        },
        animationSpec = Motion.effectsSlow(),
        label = "orbContentColor",
    )

    // Animasyon değerleri YALNIZCA çizim ve graphicsLayer içinde okunur. Böylece
    // her karede yeniden çizim olur, yeniden kompozisyon olmaz — kahraman
    // animasyon bedavaya yakın çalışır.
    val glowStrength = {
        when {
            connected -> 0.30f + breath * 0.30f
            busy -> 0.22f + breath * 0.26f
            failed -> 0.26f
            else -> 0.10f + breath * 0.06f
        }
    }

    val trackColor = scheme.onSurface.copy(alpha = 0.10f)

    Box(
        modifier = modifier
            .size(ORB_SIZE)
            .pressScale(interaction, pressedScale = 0.94f)
            .clickable(interactionSource = interaction, indication = null) {
                haptics.confirm()
                onClick()
            }
            .semantics {
                contentDescription = when {
                    connected -> "Bağlantıyı kes"
                    busy -> "Bağlanmayı iptal et"
                    else -> "Bağlan"
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val center = Offset(size.width / 2f, size.height / 2f)

            // 1) Dış ışıma
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(accent.copy(alpha = glowStrength()), Color.Transparent),
                    center = center,
                    radius = size.minDimension / 2f,
                ),
                radius = size.minDimension / 2f,
                center = center,
            )

            val strokePx = 9.dp.toPx()
            val inset = RING_INSET.toPx()
            val diameter = size.minDimension - inset * 2f
            val topLeft = Offset((size.width - diameter) / 2f, (size.height - diameter) / 2f)
            val arcSize = Size(diameter, diameter)

            // 2) Bağlanma dalgaları: peş peşe üç halka ekrana doğru yayılır.
            if (ripple.value < 1f) repeat(WAVES) { i ->
                val r = Motion.EmphasizedDecelerate.transform(
                    ((ripple.value * (1f + (WAVES - 1) * WAVE_GAP)) - i * WAVE_GAP).coerceIn(0f, 1f),
                )
                if (r > 0f && r < 1f) drawCircle(
                    color = accent.copy(alpha = (1f - r) * (0.5f - 0.1f * i)),
                    radius = diameter / 2f * (1f + 0.75f * r),
                    center = center,
                    style = Stroke(width = strokePx * (0.25f + 0.75f * (1f - r))),
                )
            }

            // 3) İz halkası
            drawArc(
                color = trackColor,
                startAngle = 0f,
                sweepAngle = 360f,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = strokePx, cap = StrokeCap.Round),
            )

        }

        // 4) Durum halkası. Bağlanırken dönen yay; bağlanınca tepeden başlayıp
        // tamamlanan halka, sonra üstünde yavaşça dolaşan parıltı. Kendi katmanında
        // durur: dönüş yalnızca katmanın açısıdır, hiçbir şey yeniden çizilmez.
        Canvas(
            Modifier
                .fillMaxSize()
                .graphicsLayer { rotationZ = if (connected && drawn.value < 1f) 0f else spin.value },
        ) {
            val center = Offset(size.width / 2f, size.height / 2f)
            val strokePx = 9.dp.toPx()
            val inset = RING_INSET.toPx()
            val diameter = size.minDimension - inset * 2f
            val topLeft = Offset((size.width - diameter) / 2f, (size.height - diameter) / 2f)
            val arcSize = Size(diameter, diameter)
            val d = drawn.value
            // Halka kapanırken parıltı yavaşça belirir.
            val shine = if (connected) ((d - 0.85f) / 0.15f).coerceIn(0f, 1f) else 1f
            if (connected && d > 0f) {
                drawArc(
                    color = accent.copy(alpha = 1f - 0.55f * shine),
                    startAngle = -90f,
                    sweepAngle = 360f * d,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = strokePx, cap = StrokeCap.Round),
                )
            }
            val sweep = if (connected) 360f * d * (if (shine > 0f) 1f else 0f) else ringSweep.value
            if (sweep > 0.5f) {
                drawArc(
                    brush = Brush.sweepGradient(
                        colors = listOf(
                            accent.copy(alpha = 0.15f),
                            accent,
                            accent.copy(alpha = 0.95f),
                            accent.copy(alpha = 0.15f),
                        ),
                        center = center,
                    ),
                    startAngle = -90f,
                    sweepAngle = sweep,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    alpha = shine,
                    style = Stroke(width = strokePx, cap = StrokeCap.Round),
                )
            }
        }

        // 5) İç yüzey: cam taban + üstüne akan dolu gradyan.
        val innerSize = ORB_SIZE - RING_INSET * 2 - 26.dp
        Box(Modifier.size(innerSize), contentAlignment = Alignment.Center) {
            GlassSurface(
                modifier = Modifier.fillMaxSize(),
                shape = CircleShape,
                level = GlassLevel.Hero,
                borderColor = scheme.onSurface.copy(alpha = 0.22f),
            ) {}
            Box(
                Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        val f = fill.value
                        alpha = f
                        // Dolarken hafifçe "şişer": sıvı dolduruyormuş hissi.
                        val s = 0.92f + 0.08f * f
                        scaleX = s
                        scaleY = s
                    }
                    .background(
                        Brush.linearGradient(
                            listOf(accent.copy(alpha = 0.95f), accent.copy(alpha = 0.55f)),
                        ),
                        CircleShape,
                    ),
            )
            OrbContent(
                state = state,
                uptimeText = uptimeText,
                onColor = contentColor,
                spin = { spin.value },
                busy = busy,
            )
        }
    }
}

@Composable
private fun OrbContent(
    state: ConnectionState,
    uptimeText: String?,
    onColor: Color,
    spin: () -> Float,
    busy: Boolean,
) {
    // Dairenin boyu sabittir: yazı çok büyütülünce "BAĞLANIYOR" ortadan bölünüp taşardı.
    val density = LocalDensity.current
    CompositionLocalProvider(LocalDensity provides Density(density.density, density.fontScale.coerceAtMost(1.3f))) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        AnimatedContent(
            targetState = state,
            transitionSpec = {
                (scaleIn(initialScale = 0.6f, animationSpec = Motion.bouncy()) + fadeIn(Motion.effectsDefault())) togetherWith
                    (scaleOut(targetScale = 1.35f, animationSpec = Motion.spatialFast()) + fadeOut(Motion.effectsFast()))
            },
            contentAlignment = Alignment.Center,
            label = "orbIcon",
        ) { current ->
            Icon(
                imageVector = connectionIcon(current),
                contentDescription = null,
                tint = onColor,
                modifier = Modifier
                    .size(34.dp)
                    // Çalışırken ikon halkayla aynı yönde döner: iki hareket birbirini
                    // destekler, ekran "meşgul" olduğunu tek bakışta anlatır.
                    .graphicsLayer { rotationZ = if (busy) spin() else 0f },
            )
        }
        Spacer(Modifier.height(10.dp))
        AnimatedContent(
            targetState = connectionLabel(state),
            transitionSpec = {
                (fadeIn(Motion.effectsDefault()) + scaleIn(initialScale = 0.9f)) togetherWith
                    (fadeOut(Motion.effectsFast()) + scaleOut(targetScale = 1.08f))
            },
            contentAlignment = Alignment.Center,
            label = "orbLabel",
        ) { label ->
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = onColor,
            )
        }
        if (uptimeText != null) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = uptimeText,
                style = NumericMedium,
                color = onColor.copy(alpha = 0.85f),
            )
        }
    }
    }
}
