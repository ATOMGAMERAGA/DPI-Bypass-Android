/*
 * Seçim hapının hareketi — yolculuk yayı, havada tutulma, ivmeyle ezilme ve camdan
 * düz dolguya devir, sabitleriyle birlikte — liquid_glass_easy paketinden
 * (pub.dev/packages/liquid_glass_easy, © 2025 Ahmed Gamil, MIT), BitChord'un
 * (github.com/kushagrasinghx/BitChord, GPL-3.0) Kotlin uyarlaması üzerinden alındı.
 */
package net.atom.dpibypass.ui.nav

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.geometry.Size
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sign

/** Bir değer ve hızı; [step] 1/240 sn'lik alt adımlarla ilerler, uzun kare onu patlatamaz. */
internal class SpringValue(private val stiffness: Double, private val damping: Double) {
    var value = 0.0
    var velocity = 0.0

    fun step(target: Double, dt: Double) {
        var left = dt
        while (left > 0) {
            val h = minOf(left, 1 / 240.0)
            velocity += (-stiffness * (value - target) - damping * velocity) * h
            value += velocity * h
            left -= h
        }
    }

    /** Hedefe fark edilmeyecek kadar yaklaştıysa oturur ve true döner. */
    fun settle(target: Double, distance: Double, speed: Double): Boolean {
        if (abs(value - target) >= distance || abs(velocity) >= speed) return false
        snap(target)
        return true
    }

    fun snap(to: Double) {
        value = to
        velocity = 0.0
    }
}

/**
 * Seçim hapının fiziği.
 *
 * Dokunuş hapı hemen kaldırır: iki eksende ayrı yaylarla dock'tan taşacak kadar
 * şişer ve yol boyunca havada kalır. Yol ayrı bir yaydır. Hap ancak hedefe
 * vardığında ([HANDOVER_START]) inmeye başlar; sürükleme ise aynı kalkışın parmakla
 * açık tutulan hâlidir. Yolda konumu iki kez türetilir: hızlanırken uzayıp basılır,
 * yavaşlarken kısalıp dikleşir. Cam, çok daha hızlı üçüncü bir yaydır.
 *
 * Geriye görülecek bir şey kalmayınca [isFlat] olur ve sekmelerin altındaki düz
 * dolgu devralır; iki görüntü aynı olduğundan geçiş görünmez.
 *
 * Konumlar sekme adımı cinsindendir: 0 ilk sekme, 1 ikinci. Okunan değerler
 * yalnızca çizimde kullanılır; hareket ne kompozisyon ne yerleşim üretir.
 */
@Stable
internal class PillMotion(private val scope: CoroutineScope, initialIndex: Int) {
    var position by mutableFloatStateOf(initialIndex.toFloat())
        private set

    /** 0 dinlenme, 1 kaldırılmış boy; ikisini de biraz aşar. */
    var liftX by mutableFloatStateOf(0f)
        private set
    var liftY by mutableFloatStateOf(0f)
        private set

    /** Camın ne kadarı açık (0..1). */
    var material by mutableFloatStateOf(0f)
        private set

    /** İvme ezilmesi: en `1 + bu`, boy `1 - bu` ile çarpılır. */
    var deviation by mutableFloatStateOf(0f)
        private set

    /** Hapın ne kadarı hâlâ cam gibi görünüyor: 1 havada, 0 düz. */
    var glassPresence by mutableFloatStateOf(0f)
        private set
    var isFlat by mutableStateOf(true)
        private set

    /** Hapın gittiği (ya da durduğu) sekme. */
    var index = initialIndex
        private set

    /** Bir sekme adımının dp boyu; ezilme bu ölçüde hesaplanır. */
    var stepDp = 0f

    /** Sistem animasyonları kapalıysa her hareket anında biter. */
    var reduceMotion = false

    private val travel = SpringValue(280.0, 31.4).apply { snap(initialIndex.toDouble()) }
    private var travelFrom = travel.value
    private var travelTarget = travel.value
    private var travelling = false

    private val riseX = SpringValue(250.0, 19.0)
    private val riseY = SpringValue(250.0, 22.1)
    private val glass = SpringValue(1000.0, 63.3)
    private var lifted = false

    private var dragging = false
    private var dragTarget = 0.0

    private var direction = 0.0
    private var easedDirection = 0.0
    private var handover = 1.0
    private var squash = 0.0
    private val acceleration = AccelerationWindow()
    private var job: Job? = null

    /** Sekme seçildi: kalk ve oraya git. Zaten oraya gidiyorsa bir şey yapmaz. */
    fun animateTo(next: Int) {
        if (next == index && !dragging) return
        if (reduceMotion) return snapTo(next)
        index = next
        dragging = false
        lifted = true
        travelTo(next)
    }

    fun snapTo(target: Int) {
        job?.cancel()
        job = null
        index = target
        travel.snap(target.toDouble())
        travelFrom = travel.value
        travelTarget = travel.value
        travelling = false
        dragging = false
        lifted = false
        listOf(riseX, riseY, glass).forEach { it.snap(0.0) }
        handover = 1.0
        rest()
        publish()
        isFlat = true
    }

    /** Parmak hapı bulunduğu yerden aldı. */
    fun startDrag() {
        dragging = true
        travelling = false
        travel.velocity = 0.0
        lifted = !reduceMotion
        direction = 0.0
        dragTarget = travel.value
        run()
    }

    fun dragTo(position: Float) {
        if (!dragging) return
        dragTarget = position.toDouble()
        run()
    }

    /** Parmak bıraktı: hap [next] sekmesine oturur, inişi dokunuştakiyle aynıdır. */
    fun release(next: Int) {
        if (!dragging) return
        if (reduceMotion) return snapTo(next)
        dragging = false
        index = next
        travelTo(next)
    }

    /** Hapın bu karedeki boyu. */
    fun liveSize(rest: Size, raised: Size): Size = Size(
        (rest.width + (raised.width - rest.width) * liftX) * (1 + deviation),
        (rest.height + (raised.height - rest.height) * liftY) * (1 - deviation),
    )

    private fun travelTo(next: Int) {
        // Yolun ortasında hedef değişirse yay hızını korur.
        travelFrom = travel.value
        travelTarget = next.toDouble()
        travelling = true
        val span = travelTarget - travelFrom
        direction = if (abs(span) < 1e-6) 0.0 else sign(span)
        run()
    }

    private fun run() {
        isFlat = false
        if (job?.isActive == true) return
        job = scope.launch {
            var last = withFrameNanos { it }
            do {
                val now = withFrameNanos { it }
                val more = tick((now - last) / 1e9, now / 1e9)
                last = now
            } while (more)
        }
    }

    /** Bir kare. Her şey yerine oturduysa false. */
    internal fun tick(dt: Double, now: Double): Boolean {
        var arrived = true
        if (travelling) {
            travel.step(travelTarget, dt)
            arrived = travel.settle(travelTarget, distance = 0.003, speed = 0.05)
        }
        if (dragging) {
            travel.value += (dragTarget - travel.value) * if (reduceMotion) 1.0 else 1 - exp(-dt / FOLLOW_TAU)
            if (abs(dragTarget - travel.value) < 0.001) travel.value = dragTarget
        } else if (arrived || progress() >= HANDOVER_START) {
            lifted = false
        }

        val lift = if (lifted) 1.0 else 0.0
        var down = !lifted
        for (spring in arrayOf(riseX, riseY, glass)) {
            spring.step(lift, dt)
            down = spring.settle(lift, distance = 0.0008, speed = 0.01) && down
        }
        if (arrived && down && !dragging) travelling = false

        if (stepDp > 0f) {
            squash = acceleration.track(travel.value * stepDp, now, dt)
            if (easedDirection == 0.0) {
                easedDirection = direction
            } else if (easedDirection != direction) {
                easedDirection += (direction - easedDirection) * (1 - exp(-dt / DIRECTION_TAU))
                if (abs(direction - easedDirection) < 0.01) easedDirection = direction
            }
            // Kuvvetin büyüklüğü korunur, işareti gidiş yönünden gelir: yolculuk
            // boyunca hap tek yönde biçim değiştirir, titremez.
            squash = squash * (1 - abs(easedDirection)) - easedDirection * abs(squash)
        }

        val flat = if (lifted) 0.0 else 1.0
        handover += (flat - handover) * (1 - exp(-dt / if (flat > handover) LANDING_TAU else TAKEOFF_TAU))
        if (abs(flat - handover) < 0.002) handover = flat

        val settled = !travelling && !dragging && down && abs(squash) < 0.0005 && handover >= 1.0
        if (settled) rest()
        publish()
        isFlat = settled
        // Parmak hapı kıpırdamadan tutuyorsa kare istenmez; [dragTo] yeniden başlatır.
        val held = dragging && raisedTo(if (lifted) 1.0 else 0.0) && travel.value == dragTarget && abs(squash) < 0.0005 && handover == flat
        if (held) {
            acceleration.clear()
            squash = 0.0
        }
        return !settled && !held
    }

    private fun raisedTo(at: Double) = riseX.value == at && riseY.value == at && glass.value == at

    private fun rest() {
        acceleration.clear()
        squash = 0.0
        direction = 0.0
        easedDirection = 0.0
    }

    private fun publish() {
        position = travel.value.toFloat()
        liftX = riseX.value.toFloat()
        liftY = riseY.value.toFloat()
        material = glass.value.coerceIn(0.0, 1.0).toFloat()
        deviation = squash.toFloat()
        glassPresence = (1 - handover).coerceIn(0.0, 1.0).toFloat()
    }

    private fun progress(): Double {
        val span = abs(travelTarget - travelFrom)
        return if (span < 1e-6) 1.0 else 1 - abs(travelTarget - travel.value) / span
    }

    private companion object {
        const val HANDOVER_START = 0.92
        const val LANDING_TAU = 0.09
        const val TAKEOFF_TAU = 0.05
        const val FOLLOW_TAU = 0.05
        const val DIRECTION_TAU = 0.25
    }
}

/**
 * Son 0,3 saniyedeki konumdan ortalama ivme ve ona denk gelen ezilme. Tek gürültülü
 * kare hapı oynatmasın diye sonuç yumuşatılır. Halka tampon: karede bellek ayırmaz.
 */
internal class AccelerationWindow {
    private val at = DoubleArray(CAPACITY)
    private val x = DoubleArray(CAPACITY)
    private var end = 0
    private var count = 0
    private var value = 0.0

    fun clear() {
        count = 0
        value = 0.0
    }

    fun track(position: Double, now: Double, dt: Double): Double {
        at[end] = now
        x[end] = position
        end = (end + 1) % CAPACITY
        count = minOf(count + 1, CAPACITY)
        while (now - at[oldest()] > WINDOW) count--
        val raw = (average() * SENSITIVITY).coerceIn(-MAX_DEFORMATION, MAX_DEFORMATION)
        value += (raw - value) * (dt / RESPONSE).coerceIn(0.0, 1.0)
        return value
    }

    private fun oldest() = (end - count + CAPACITY) % CAPACITY

    private fun average(): Double {
        var total = 0.0
        var samples = 0
        var lastSpeed = 0.0
        var lastMid = 0.0
        var hasSpeed = false
        for (n in 1 until count) {
            val i = (oldest() + n) % CAPACITY
            val prev = (i - 1 + CAPACITY) % CAPACITY
            val dt = at[i] - at[prev]
            if (dt <= 0) continue
            val speed = (x[i] - x[prev]) / dt
            val mid = (at[i] + at[prev]) / 2
            if (hasSpeed) {
                total += (speed - lastSpeed) / (mid - lastMid)
                samples++
            }
            lastSpeed = speed
            lastMid = mid
            hasSpeed = true
        }
        return if (samples == 0) 0.0 else total / samples
    }

    private companion object {
        /** 0,3 sn × 240 Hz ve biraz pay. */
        const val CAPACITY = 80
        const val WINDOW = 0.3
        const val SENSITIVITY = 0.00007
        const val MAX_DEFORMATION = 0.12
        const val RESPONSE = 0.18
    }
}
