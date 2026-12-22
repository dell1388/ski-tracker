package dev.skitracker

import android.graphics.Bitmap
import android.util.Log
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.FixMethodOrder
import org.junit.Rule
import org.junit.Test
import org.junit.runners.MethodSorters
import java.io.File

@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class ZoomUiTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun shot(name: String) {
        rule.waitForIdle(); Thread.sleep(400)
        val b = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() ?: return
        val dir = File(ctx.getExternalFilesDir(null), "shots").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 90, it) }
    }
    private fun log(s: String) = Log.i("ZOOMTEST", s)
    private fun demo() { if (SessionStore.list(ctx).isEmpty()) SessionStore.addDemoSeason(ctx, 5) }
    private fun list() = rule.onAllNodes(hasScrollToNodeAction())[0]
    private fun to(m: SemanticsMatcher) { list().performScrollToNode(m); rule.waitForIdle() }
    private fun top(tag: String) = rule.onNodeWithTag(tag).fetchSemanticsNode().positionInRoot.y
    private fun ends(): Pair<String, String> {
        fun t(tag: String) = rule.onAllNodesWithTag(tag, useUnmergedTree = true)[0].fetchSemanticsNode().config[SemanticsProperties.Text].joinToString { it.text }
        return t("from") to t("to")
    }
    private fun full() = rule.onAllNodesWithText("Full view", useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
    private fun TouchInjectionScope.pinchOut(cx: Float = width * 0.5f, a: Float = 40f, b: Float = 300f) =
        pinch(Offset(cx - a, centerY), Offset(cx - b, centerY + 10), Offset(cx + a, centerY), Offset(cx + b, centerY - 10), 400)
    private fun openDay() {
        demo()
        rule.onNodeWithText("Days").performClick()
        val t = SessionStore.title(SessionStore.load(ctx, SessionStore.list(ctx).first()).startMs)
        rule.waitUntil(60_000) { rule.onAllNodesWithText(t, substring = true).fetchSemanticsNodes().isNotEmpty() }
        rule.onAllNodesWithText(t, substring = true)[0].performClick()
        rule.waitUntil(60_000) { rule.onAllNodesWithTag("altitude").fetchSemanticsNodes().isNotEmpty() }
        rule.waitForIdle()
    }

    @Test fun a_day() {
        openDay()
        Thread.sleep(1500); shot("01-day-full")
        val whole = ends(); assertTrue(full())
        // One finger up over the graph scrolls the page and leaves the graph alone.
        var y = top("altitude")
        rule.onNodeWithTag("altitude").performTouchInput { swipeUp(startY = bottom - 5, endY = top + 5, durationMillis = 600) }
        rule.waitForIdle()
        assertTrue("page scrolled: $y -> ${top("altitude")}", top("altitude") < y - 100); assertTrue(full())
        to(hasText("Pinch to zoom")); list().performTouchInput { swipeDown() }; rule.waitForIdle()

        // Two fingers zoom without moving the page.
        y = top("altitude")
        rule.onNodeWithTag("altitude").performTouchInput { pinchOut() }
        rule.waitForIdle()
        assertFalse("zoomed", full()); assertEquals("page still", y, top("altitude"), 1f)
        val z = ends(); log("whole $whole zoomed $z"); assertNotEquals(whole, z)
        shot("02-day-zoomed")
        // Even a pinch straight up and down.
        rule.onNodeWithTag("altitude").performTouchInput { pinch(Offset(centerX, centerY - 40), Offset(centerX, top + 5), Offset(centerX, centerY + 40), Offset(centerX, bottom - 5), 400) }
        rule.waitForIdle(); assertEquals("page still, tall pinch", y, top("altitude"), 1f); assertNotEquals(z, ends())
        // Sideways moves the graph, not the page.
        val before = ends()
        rule.onNodeWithTag("altitude").performTouchInput { swipeLeft() }
        rule.waitForIdle(); assertEquals(y, top("altitude"), 1f); assertNotEquals("moved", before, ends()); log("moved $before -> ${ends()}")
        shot("03-day-moved")
        // Up still scrolls the page while zoomed.
        val at = ends()
        rule.onNodeWithTag("altitude").performTouchInput { swipeUp(startY = bottom - 5, endY = top + 5, durationMillis = 600) }
        rule.waitForIdle(); assertTrue("page scrolls while zoomed", top("altitude") < y - 100)
        list().performTouchInput { swipeDown() }; rule.waitForIdle()
        assertEquals("graph kept", at, ends())
        // The speed graph further down shows the same stretch, and it survives scrolling away.
        list().performScrollToNode(hasTestTag("speed")); list().performTouchInput { swipeUp(startY = centerY + 300, endY = centerY - 300, durationMillis = 800) }; rule.waitForIdle()
        assertFalse(full()); shot("04-speed-zoomed")
        rule.onAllNodesWithText("Full view", useUnmergedTree = true)[0].performClick(); rule.waitForIdle()
        assertTrue("Full view resets", full()); shot("05-speed-full")
        rule.onNodeWithTag("speed").performTouchInput { doubleClick(Offset(width * 0.7f, centerY)) }; rule.waitForIdle()
        assertFalse("double-tap zooms", full()); shot("06-speed-doubletap")
        rule.onNodeWithTag("speed").performTouchInput { doubleClick() }; rule.waitForIdle()
        assertTrue("double-tap resets", full())
        // Pinching hard can't break it; pinching in ends at the full view.
        repeat(6) { rule.onNodeWithTag("speed").performTouchInput { pinchOut() } }; rule.waitForIdle(); shot("07-speed-closest"); log("closest ${ends()}")
        repeat(9) { rule.onNodeWithTag("speed").performTouchInput { pinchOut(a = 300f, b = 40f) } }; rule.waitForIdle()
        assertTrue("pinch in returns to full", full())
        // How long a pinch frame takes.
        val s = SessionStore.load(ctx, SessionStore.list(ctx).first())
        log("track ${s.track.size}")
    }

    @Test fun b_run() {
        openDay()
        to(hasText("Run 1 ", substring = true)); rule.onAllNodesWithText("Run 1 ", substring = true)[0].performClick()
        rule.waitUntil(20_000) { rule.onAllNodesWithText("← Day").fetchSemanticsNodes().isNotEmpty() }
        list().performScrollToNode(hasTestTag("run speed")); rule.waitForIdle(); shot("10-run-full")
        rule.onNodeWithTag("run speed").performTouchInput { pinchOut() }; rule.waitForIdle()
        assertFalse(full()); log("run ${ends()}"); shot("11-run-zoomed")
        list().performScrollToNode(hasTestTag("g-force")); rule.waitForIdle(); shot("12-force-zoomed")
        repeat(4) { rule.onNodeWithTag("g-force").performTouchInput { pinchOut() } }; rule.waitForIdle(); shot("13-force-closest"); log("run closest ${ends()}")
        list().performScrollToNode(hasTestTag("profile")); rule.waitForIdle(); shot("14-profile-closest")
    }

    @Test fun c_heat() {
        demo()
        rule.onNodeWithText("Season").performClick()
        rule.waitUntil(90_000) { rule.onAllNodesWithText("Vertical").fetchSemanticsNodes().isNotEmpty() }
        list().performScrollToNode(hasText("Heat map", substring = true)); rule.waitForIdle()
        rule.waitUntil(60_000) { rule.onAllNodesWithTag("heat map").fetchSemanticsNodes().isNotEmpty() }
        list().performScrollToNode(hasText("Tap a trail", substring = true)); Thread.sleep(9000); shot("20-heat-runs")
        val y = top("heat map")
        var hit = false
        for (fy in listOf(0.5f, 0.4f, 0.6f, 0.3f, 0.7f)) { for (fx in listOf(0.5f, 0.4f, 0.6f, 0.3f, 0.7f)) {
            rule.onNodeWithTag("heat map").performTouchInput { click(Offset(width * fx, height * fy)) }
            rule.mainClock.advanceTimeBy(500); rule.waitForIdle()
            if (rule.onAllNodesWithText("Tap a trail", substring = true).fetchSemanticsNodes().isEmpty()) { hit = true; break }
        }; if (hit) break }
        assertTrue("tap finds a trail", hit); assertEquals(y, top("heat map"), 1f); shot("21-heat-tapped")
        rule.onNodeWithText("Speed").performClick(); rule.waitForIdle(); Thread.sleep(800); shot("22-heat-speed")
        rule.onNodeWithTag("heat map").performTouchInput { pinch(Offset(centerX - 60, centerY), Offset(centerX - 260, centerY), Offset(centerX + 60, centerY), Offset(centerX + 260, centerY), 500) }
        rule.waitForIdle(); assertEquals(y, top("heat map"), 1f); Thread.sleep(6000); shot("23-heat-speed-zoomed")
        rule.onNodeWithText("Most skied").performClick(); rule.waitForIdle()
        assertTrue("tapped spot kept after zoom", rule.onAllNodesWithText("Tap a trail", substring = true).fetchSemanticsNodes().isEmpty()); Thread.sleep(1500); shot("24-heat-runs-zoomed")
        rule.onNodeWithTag("heat map").performTouchInput { swipeUp(startY = bottom - 20, endY = top + 20, durationMillis = 600) }; rule.waitForIdle()
        assertTrue("page scrolls over the map", rule.onAllNodesWithTag("heat map").fetchSemanticsNodes().isEmpty() || top("heat map") < y - 100)
    }
}
