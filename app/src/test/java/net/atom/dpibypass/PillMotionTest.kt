package net.atom.dpibypass

import androidx.compose.ui.geometry.Size
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import net.atom.dpibypass.ui.nav.PillMotion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Dock hapının fiziği; kareler elle ilerletilir. */
class PillMotionTest {
    // Kapsam iptal edilmiş: hareketin kendi kare döngüsü başlamaz, saat testindir.
    private val scope = CoroutineScope(Job()).apply { cancel() }
    private var now = 0.0

    private fun pill(at: Int = 0) = PillMotion(scope, at).apply { stepDp = 80f }

    /** Durana dek [fps] ile ilerletir; geçen süreyi (sn) verir. */
    private fun PillMotion.settle(fps: Int = 120, onFrame: () -> Unit = {}): Double {
        val start = now
        do {
            now += 1.0 / fps
            val more = tick(1.0 / fps, now)
            onFrame()
            assertTrue("hap durmadı", now - start < 5)
        } while (more)
        return now - start
    }

    @Test fun tapTravelsLiftsAndLandsFlat() {
        val pill = pill()
        var highest = 0f
        pill.animateTo(3)
        assertFalse(pill.isFlat)
        val took = pill.settle { highest = maxOf(highest, pill.liftY) }
        assertTrue("hap kalkmadı: $highest", highest > 0.9f)
        assertTrue("çok yavaş: $took", took < 1.5)
        assertTrue(pill.isFlat)
        assertEquals(3f, pill.position, 0f)
        assertEquals(Size(80f, 54f), pill.liveSize(Size(80f, 54f), Size(105f, 71f)))
    }

    @Test fun slowFramesDoNotBlowUp() {
        val pill = pill()
        pill.animateTo(4)
        pill.settle(fps = 8) { assertTrue("${pill.position}", pill.position in -0.5f..4.5f) }
        assertEquals(4f, pill.position, 0f)
    }

    @Test fun retargetMidwayEndsOnLastTab() {
        val pill = pill()
        pill.animateTo(4)
        repeat(12) { now += 1 / 120.0; pill.tick(1 / 120.0, now) }
        pill.animateTo(1)
        pill.settle()
        assertEquals(1f, pill.position, 0f)
    }

    @Test fun heldPillStopsAskingForFramesUntilItMoves() {
        val pill = pill()
        pill.startDrag()
        pill.dragTo(2.4f)
        pill.settle()
        assertFalse("tutulan hap cam kalmalı", pill.isFlat)
        assertEquals(2.4f, pill.position, 0.001f)
        pill.dragTo(2.6f)
        pill.settle()
        pill.release(3)
        pill.settle()
        assertTrue(pill.isFlat)
        assertEquals(3f, pill.position, 0f)
    }

    @Test fun reducedMotionJumps() {
        val pill = pill().apply { reduceMotion = true }
        pill.animateTo(2)
        assertTrue(pill.isFlat)
        assertEquals(2f, pill.position, 0f)
    }
}
