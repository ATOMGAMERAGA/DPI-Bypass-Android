package net.atom.dpibypass.ui.design

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import net.atom.dpibypass.ui.theme.Motion

// ---------------------------------------------------------------------------
// Giriş (entrance) animasyonu.
//
// Ekranlar hazır hâlde "yapışmaz"; içerik blokları sırayla, birkaç kare arayla
// aşağıdan yukarı süzülerek ve hafifçe büyüyerek belirir. Bu kademeli giriş
// (stagger) gözü doğal okuma sırasına — yukarıdan aşağı — yönlendirir ve
// açılışı hızlı hissettirir.
//
// Üç şey aynı anda değişir ama farklı hızlarda: opaklık en hızlı biter, konum
// ortada, ölçek en son oturur. Hepsi aynı anda bitseydi hareket "mekanik"
// görünürdü; kademe farkı ona ağırlık kazandırır.
//
// Tüm okuma graphicsLayer içinde, yani ÇİZİM aşamasında yapılır: animasyon
// boyunca tek bir yeniden kompozisyon bile tetiklenmez.
// ---------------------------------------------------------------------------

@Composable
fun rememberEntrance(durationMs: Int = 760): State<Float> {
    if (!rememberAnimationsEnabled()) return remember { mutableFloatStateOf(1f) }
    var started by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { started = true }
    return animateFloatAsState(
        targetValue = if (started) 1f else 0f,
        animationSpec = tween(durationMs, easing = Motion.EmphasizedDecelerate),
        label = "entrance",
    )
}

/** Blok başına gecikme oranı — [index] büyüdükçe blok biraz daha geç belirir. */
private const val STAGGER_STEP = 0.075f

/** Her bloğun kendi animasyonunun kapladığı oran (üst üste biner). */
private const val BLOCK_SPAN = 0.5f

fun Modifier.entrance(progress: () -> Float, index: Int = 0): Modifier = graphicsLayer {
    val local = ((progress() - index * STAGGER_STEP) / BLOCK_SPAN).coerceIn(0f, 1f)
    // Opaklık önce dolar (kare 0.75'te tamam), hareket ve ölçek arkadan gelir.
    alpha = (local / 0.75f).coerceAtMost(1f)
    // Yarı saydam her blok için ayrı bir ekran dışı tampon açılmasın.
    compositingStrategy = CompositingStrategy.ModulateAlpha
    translationY = (1f - local) * 28.dp.toPx()
    val s = 0.96f + 0.04f * local
    scaleX = s
    scaleY = s
    transformOrigin = TransformOrigin(0.5f, 0f)
}

/**
 * [AppScreen] içindeki başlık ve kartlara sıra numarası verir: her biri ilk kez
 * çizilirken sırasını alır ve yukarıdan aşağı yerleşir. Sonradan açılan kartlar
 * animasyon bittiği için beklemeden görünür.
 */
class EntranceQueue(internal val progress: State<Float>) {
    private var next = 0
    internal fun take(): Int = next++.coerceAtMost(LAST_INDEX)

    private companion object {
        /** Bundan sonrakiler ekranın altındadır; hepsi son sırayla birlikte gelir. */
        const val LAST_INDEX = 6
    }
}

/**
 * Ekranı tek karede değil, KARE KARE kurar. Uzun bir sayfanın (Ayarlar: 10+ kart) tamamı
 * ilk karede kurulunca sekme geçişi o karede takılıyordu. Kartlar sıra numarası alır; ilk
 * [FIRST_CARDS] tanesi hemen, kalanlar her karede birer birer eklenir. Ekrana sığanlar
 * kendi giriş animasyonu daha başlamadan hazır olur, gerisi zaten ekranın altındadır.
 */
@Stable
class CardGate {
    private var taken = 0
    internal var open by mutableIntStateOf(FIRST_CARDS)
        private set

    internal fun take(): Int = taken++
    /** Sıradaki kartın numarası; başlıklar kendi kartlarıyla birlikte gelir. */
    internal fun peek(): Int = taken

    internal suspend fun run() {
        while (open <= taken) {
            withFrameNanos { }
            open++
        }
        open = Int.MAX_VALUE
    }

    private companion object {
        const val FIRST_CARDS = 2
    }
}

val LocalCardGate = staticCompositionLocalOf<CardGate?> { null }

@Composable
fun rememberCardGate(): CardGate {
    val gate = remember { CardGate() }
    LaunchedEffect(gate) { gate.run() }
    return gate
}

/** Sırası gelmeden false; [LocalCardGate] yoksa hep true. */
@Composable
internal fun gateOpen(header: Boolean = false): Boolean {
    val gate = LocalCardGate.current ?: return true
    val open = remember(gate) {
        val index = if (header) gate.peek() else gate.take()
        derivedStateOf { index < gate.open }
    }
    return open.value
}

val LocalEntranceQueue = staticCompositionLocalOf<EntranceQueue?> { null }

/** Sıradaki giriş animasyonu; [AppScreen] dışında hiçbir şey yapmaz. */
@Composable
internal fun Modifier.queuedEntrance(): Modifier {
    val queue = LocalEntranceQueue.current ?: return this
    val index = remember(queue) { queue.take() }
    return entrance({ queue.progress.value }, index)
}
