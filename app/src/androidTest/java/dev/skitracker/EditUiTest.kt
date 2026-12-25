package dev.skitracker

import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.util.Log
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import dev.skitracker.core.Activity
import dev.skitracker.core.Edits
import dev.skitracker.core.Span
import org.junit.Assert.*
import org.junit.FixMethodOrder
import org.junit.Rule
import org.junit.Test
import org.junit.runners.MethodSorters
import java.io.File

@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class EditUiTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun shot(name: String) {
        rule.waitForIdle(); Thread.sleep(500)
        val b = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() ?: return
        File(ctx.getExternalFilesDir(null), "shots").apply { mkdirs() }.let { File(it, "$name.png").outputStream().use { o -> b.compress(Bitmap.CompressFormat.PNG, 90, o) } }
    }
    private fun log(s: String) = Log.i("EDITTEST", s)
    private val id get() = SessionStore.list(ctx).first()
    private fun saved(): List<Span> = Edits.segments(SessionStore.load(ctx, id, useCache = false))
    private fun text(tag: String) = rule.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().config[SemanticsProperties.Text].joinToString { it.text }
    private fun list() = rule.onNodeWithTag("editor")
    private fun wait(what: String) = try { rule.waitUntil(60_000) { rule.onAllNodesWithText(what, substring = true).fetchSemanticsNodes().isNotEmpty() } } catch (e: Throwable) {
        log("waited for '$what'; days ${SessionStore.list(ctx).map { it to SessionStore.load(ctx, it).startMs }}"); runCatching { rule.onAllNodes(isRoot()).printToLog("EDITTEST") }; runCatching { shot("99-stuck-${what.take(8).filter { it.isLetterOrDigit() }}") }; throw e }
    private fun openDay() {
        if (SessionStore.list(ctx).isEmpty()) SessionStore.addDemoSeason(ctx, 2)
        (rule.onAllNodesWithText("Days") .filter(hasClickAction()))[0].performClick()
        val t = SessionStore.title(SessionStore.load(ctx, id).startMs)
        wait(t); rule.onAllNodesWithText(t, substring = true)[0].performClick()
        rule.waitUntil(60_000) { rule.onAllNodesWithTag("altitude").fetchSemanticsNodes().isNotEmpty() }
    }
    private fun openEditor() {
        rule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Edit segments", substring = true))
        rule.onNodeWithText("Edit segments", substring = true).performClick()
        rule.waitUntil(60_000) { rule.onAllNodesWithTag("segment chart").fetchSemanticsNodes().isNotEmpty() }
    }
    private fun click(m: SemanticsMatcher) { list().performScrollToNode(m); rule.onNode(m).performClick(); rule.waitForIdle() }
    private fun tap(tag: String) { rule.onNodeWithTag("editor").performScrollToNode(hasAnyDescendant(hasTestTag(tag)) or hasTestTag(tag)); rule.onNodeWithTag(tag).performClick(); rule.waitForIdle() }

    @Test fun a_editEverything() {
        SessionStore.removeDemos(ctx)
        openDay(); wait("Edit segments"); shot("01-day")
        val before = saved(); val runs = before.count { it.activity == Activity.SKIING }
        openEditor(); shot("02-editor")
        assertEquals("tabs are gone", 0, rule.onAllNodesWithText("Season").fetchSemanticsNodes().size)
        // Pick from the list.
        list().performScrollToNode(hasText("Run 3")); shot("03-list")
        rule.onAllNodesWithText("Run 3")[0].performClick(); rule.waitForIdle()
        assertEquals("  Run 3", text("picked")); shot("04-run3")
        val i = before.withIndex().filter { it.value.activity == Activity.SKIING }[2].index
        // Every state, by tap.
        for (a in Activity.entries.filter { it != Activity.SKIING } + Activity.SKIING) {
            tap("state ${a.name}")
            assertEquals(a, saved().first { (before[i].startMs + before[i].endMs) / 2 in it.startMs until it.endMs }.activity)
        }
        assertEquals("back to skiing leaves no edit", before, saved()); assertTrue(SessionStore.edits(ctx, id).isEmpty())
        tap("state WALKING"); shot("05-walking"); tap("state SKIING")
        // Drag the end earlier, then later over the next one.
        val chart = rule.onNodeWithTag("segment chart")
        val len = before[i].endMs - before[i].startMs; val pad = maxOf(len / 2, 45_000L)
        val from = maxOf(before.first().startMs, before[i].startMs - pad); val to = minOf(before.last().endMs, before[i].endMs + pad)
        fun f(t: Long) = (t - from).toFloat() / (to - from)
        chart.performTouchInput { down(Offset(width * f(before[i].endMs) + 10, height * 0.5f)); repeat(20) { moveBy(Offset(-width * 0.01f, 0f), 16) } }
        shot("06-dragging"); assertEquals("nothing saved mid-drag", before, saved())
        chart.performTouchInput { up() }; rule.waitForIdle(); shot("07-dragged")
        val now = saved()
        log("end ${before[i].endMs} -> ${now[i].endMs}, asked ${before[i].endMs - (0.2 * (to - from)).toLong()}")
        assertEquals(before[i].endMs - 0.2 * (to - from), now[i].endMs.toDouble(), 0.03 * (to - from))
        assertEquals(now[i].endMs, now[i + 1].startMs); assertEquals(before[i + 1].endMs, now[i + 1].endMs)
        // Nudge.
        tap("End +10 s"); assertEquals(now[i].endMs + 10_000, saved()[i].endMs); tap("Start −1 min"); shot("08-nudged")
        assertEquals(before[i].startMs - 60_000.0, saved().first { it.endMs == now[i].endMs + 10_000 }.startMs.toDouble(), 1500.0)
        assertEquals(1, SessionStore.edits(ctx, id).size)
        rule.onNodeWithText("Undo").performClick(); rule.waitForIdle(); assertEquals(before, saved())
        // Split, make the middle a break, join.
        click(hasText("Split")); assertEquals("  Run 4", text("picked")); assertEquals(before.size + 1, saved().size); shot("09-split")
        click(hasText("Split")); rule.onNodeWithContentDescription("Previous segment").performClick(); rule.waitForIdle()
        tap("state BREAK"); shot("10-break"); assertEquals(runs + 1, saved().count { it.activity == Activity.SKIING })
        click(hasText("Join before")); assertEquals(Activity.BREAK, saved()[i].activity); shot("11-joined")
        repeat(4) { rule.onNodeWithText("Undo").performClick(); rule.waitForIdle() }; assertEquals(before, saved())
        // Tap a neighbour on the chart; slide along the strip.
        chart.performTouchInput { click(Offset(8f, height * 0.4f)) }; rule.waitForIdle(); shot("12-neighbour"); assertNotEquals("  Run 3", text("picked"))
        rule.onNodeWithTag("day strip").performTouchInput { swipe(Offset(width * 0.1f, centerY), Offset(width * 0.999f, centerY), 600) }; rule.waitForIdle(); shot("13-last")
        assertTrue(SessionStore.edits(ctx, id).isEmpty())
        // Map and trim further down.
        list().performScrollToNode(hasText("Where it was")); Thread.sleep(3000); shot("14-map")
        list().performScrollToNode(hasText("Keep the day from", substring = true)); shot("15-trim")
    }

    @Test fun b_theDayFollows() {
        SessionStore.saveEdits(ctx, id, emptyList())
        openDay(); val s = SessionStore.load(ctx, id); openEditor()
        list().performScrollToNode(hasText("Run 2")); rule.onAllNodesWithText("Run 2")[0].performClick(); rule.waitForIdle()
        tap("state LIFT")
        val t = SessionStore.load(ctx, id); assertEquals(s.runCount - 1, t.runCount)
        rule.onNodeWithText("← Done").performClick(); wait("Edit segments (edited)")
        shot("20-day-after"); rule.onNode(hasScrollToNodeAction()).performScrollToIndex(0); rule.waitForIdle(); shot("21-day-top")
        rule.onNodeWithText(Units.fromPrefs(ctx).alt(t.totalVerticalM)).assertExists()
        rule.onAllNodesWithText("Season").filter(hasClickAction())[0].performClick(); wait("Vertical"); shot("22-season")
        // Fixes made with 0.20 still open, and undo.
        val run = s.runs[4]
        File(SessionStore.dir(ctx, id), "edits.txt").writeText("split ${Edits.at(run)}\ntype ${Edits.at(run) + 20_000} LIFT\ntrim ${s.legs[1].startMs} ${s.endMs}\n"); SessionStore.invalidate(id)
        openDay(); openEditor(); shot("23-old-fixes")
        assertEquals(3, SessionStore.edits(ctx, id).size)
        repeat(3) { rule.onNodeWithText("Undo").performClick(); rule.waitForIdle() }
        assertEquals(Edits.segments(s), saved()); rule.onNodeWithText("Undo").assertIsNotEnabled()
        rule.activity.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }; wait("Edit segments")
    }

    @Test fun c_speed() {
        SessionStore.saveEdits(ctx, id, emptyList()); openDay(); openEditor()
        val chart = rule.onNodeWithTag("segment chart")
        var a = System.nanoTime()
        repeat(10) { tap("End +10 s") }; log("nudge ${(System.nanoTime() - a) / 1e7} ms each with test overhead")
        a = System.nanoTime(); chart.performTouchInput { swipe(Offset(width * 0.7f, centerY), Offset(width * 0.3f, centerY), 500) }; rule.waitForIdle(); log("drag 500 ms took ${(System.nanoTime() - a) / 1e6} ms")
        val e = dev.skitracker.core.Editing.of(SessionStore.loadUnedited(ctx, id), emptyList()).pick(6)
        a = System.nanoTime(); var x = e; repeat(20) { x = x.moveEnd(x.span.endMs + 1000) }; log("one change ${(System.nanoTime() - a) / 2e7} ms, track ${e.day.track.size}")
        // On its side.
        rule.activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE; Thread.sleep(3000)
        openDay(); openEditor(); shot("30-side"); list().performScrollToNode(hasText("Split")); shot("31-side-down")
        rule.activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT; Thread.sleep(2000)
    }
}
