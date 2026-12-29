package dev.skitracker

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.util.Log
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.content.FileProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.skitracker.core.*
import org.junit.Assert.*
import org.junit.FixMethodOrder
import org.junit.Rule
import org.junit.Test
import org.junit.runners.MethodSorters
import java.io.File

@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class CompareUiTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val ui get() = InstrumentationRegistry.getInstrumentation().uiAutomation
    private fun shot(name: String) {
        rule.waitForIdle(); Thread.sleep(600); raw(name)
    }
    private fun raw(name: String) {
        val b = ui.takeScreenshot() ?: return
        File(ctx.getExternalFilesDir(null), "shots").apply { mkdirs() }.let { File(it, "$name.png").outputStream().use { o -> b.compress(Bitmap.CompressFormat.PNG, 90, o) } }
    }
    private fun log(s: String) = Log.i("CMPTEST", s)
    private fun wait(what: String) = try { rule.waitUntil(60_000) { rule.onAllNodesWithText(what, substring = true).fetchSemanticsNodes().isNotEmpty() } } catch (e: Throwable) {
        log("waited for '$what'"); runCatching { rule.onAllNodes(isRoot()).printToLog("CMPTEST") }; runCatching { raw("99-stuck-${what.filter { it.isLetterOrDigit() }.take(10)}") }; throw e }
    private fun open() { rule.waitUntil(60_000) { rule.onAllNodesWithTag("comparison").fetchSemanticsNodes().isNotEmpty() }; rule.waitForIdle() }
    private fun page() = rule.onNodeWithTag("comparison")
    private fun ids() = SessionStore.list(ctx)

    /** A made-up friend: same date and mountain as the newest demo day, another way down. */
    private fun friend(seed: Int = 77, days: Int = 0, dense: Boolean = false): DayRecord {
        val d = DemoData.generateDay(ids().first().toLong() + 25 * 60_000 - days * 86_400_000L, seed)
        var s = SkiAnalyzer.analyze(d.gps, d.baro, d.jumps, d.motion)
        if (dense) s = s.copy(track = s.track.zipWithNext().flatMap { (p, q) -> val n = ((q.tMs - p.tMs) / 200).toInt().coerceIn(1, 5)
            (0 until n).map { k -> p.copy(tMs = p.tMs + k * (q.tMs - p.tMs) / n, lat = p.lat + (q.lat - p.lat) * k / n, lon = p.lon + (q.lon - p.lon) * k / n) } })
        return DayRecord("x", s, TrailMatcher.match(s, Overpass.parse(d.pistesJson)), "Keystone Resort", java.time.ZoneId.systemDefault())
    }
    private fun file(text: ByteArray, name: String): Uri {
        val f = File(SessionStore.exports(ctx), name); f.writeBytes(text)
        return FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
    }
    private fun send(uri: Uri, how: String = Intent.ACTION_VIEW) {
        val i = Intent(how).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (how == Intent.ACTION_VIEW) i.setDataAndType(uri, "application/octet-stream") else i.setType("application/octet-stream").putExtra(Intent.EXTRA_STREAM, uri)
        val to = ctx.packageManager.queryIntentActivities(i, 0).filter { it.activityInfo.packageName == ctx.packageName }
        assertEquals("$how opens Frostbyte", 1, to.size); log("$how shows as '${to[0].loadLabel(ctx.packageManager)}'")
        rule.runOnUiThread { rule.activity.startActivity(i.setPackage(ctx.packageName)) }
    }
    private fun tab(t: String) { rule.onAllNodesWithText(t).filter(hasClickAction())[0].performClick(); rule.waitForIdle() }
    private fun scroll(tag: String) { page().performScrollToNode(hasTestTag(tag) or hasAnyDescendant(hasTestTag(tag))); rule.waitForIdle() }

    @Test fun a_send() {
        SessionStore.removeDemos(ctx); FriendStore.list(ctx).forEach { FriendStore.delete(ctx, it.day.id) }
        SessionStore.addDemoSeason(ctx, 3); DataEvents.changed()
        tab("Days"); val t = SessionStore.title(SessionStore.load(ctx, ids().first()).startMs); wait(t); shot("01-days")
        rule.onAllNodesWithText(t, substring = true)[0].performClick(); wait("Top speed")
        rule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Send to a friend")); shot("02-day")
        rule.onNodeWithText("Send to a friend").performClick(); wait("Your name")
        rule.onNodeWithTag("share name").performTextReplacement("Ben  <b>"); shot("03-send")
        rule.onNodeWithText("Send").performClick()
        rule.waitUntil(30_000) { File(ctx.cacheDir, "exports").listFiles().orEmpty().any { it.name.endsWith(".frostbyte") } }
        Thread.sleep(9000); raw("04-share-sheet"); ui.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK); Thread.sleep(1500)
        val f = File(ctx.cacheDir, "exports").listFiles()!!.first { it.name.endsWith(".frostbyte") }
        val back = f.inputStream().use { SharedDay.read(it, "x") }
        log("sent ${f.name}, ${f.length() / 1000} kB, from '${back.name}'")
        assertEquals("Ben <b>", back.name); assertTrue(back.demo); assertEquals(SessionStore.load(ctx, ids().first()).runCount, back.day.summary.runCount)
    }

    @Test fun b_openAndCompare() {
        val before = ids(); val season = before.sumOf { SessionStore.record(ctx, it).summary.totalVerticalM }
        val o = java.io.ByteArrayOutputStream(); val sam = friend(); SharedDay.write(o, sam, "Sam", true)
        File(ctx.getExternalFilesDir(null), "sam.frostbyte").writeBytes(o.toByteArray())
        send(file(o.toByteArray(), "sam.frostbyte")); wait("Sam's ski day"); shot("10-open")
        assertTrue("not kept before the tap", FriendStore.list(ctx).isEmpty())
        rule.onNodeWithText("Add and compare").performClick(); open(); Thread.sleep(6000); shot("11-compare")
        rule.onAllNodesWithText("  You", substring = true)[0].assertExists()
        val u = Units.fromPrefs(ctx); val mine = SessionStore.load(ctx, ids().first())
        rule.onNodeWithTag("numbers", useUnmergedTree = true).assert(hasAnyDescendant(hasText(u.alt(mine.totalVerticalM))) and hasAnyDescendant(hasText(u.alt(sam.summary.totalVerticalM))))
        assertEquals("days untouched", before, ids()); assertEquals(season, ids().sumOf { SessionStore.record(ctx, it).summary.totalVerticalM }, 0.001)
        scroll("compare map"); Thread.sleep(8000); shot("12-map")
        scroll("compare slider")
        rule.onNodeWithTag("compare slider").performTouchInput { click(Offset(width * 0.4f, centerY)) }; shot("13-slider")
        rule.onNodeWithText("Drag to see", substring = true).assertDoesNotExist()
        for ((i, x) in listOf("compare vertical", "compare altitude", "compare speed", "compare time at speed").withIndex()) { scroll(x); shot("14-$i") }
        scroll("compare altitude")
        rule.onNodeWithTag("compare altitude").performTouchInput { pinch(Offset(width * .45f, centerY), Offset(width * .2f, centerY), Offset(width * .55f, centerY), Offset(width * .8f, centerY), 300) }
        rule.waitForIdle(); assertTrue(rule.onAllNodesWithText("Full view").fetchSemanticsNodes().isNotEmpty()); shot("15-zoomed")
        scroll("pick run 1"); shot("16-runs"); rule.onNodeWithTag("pick run 2").performClick(); rule.waitForIdle(); shot("17-pick")
        rule.onAllNodes(hasText("Run 14 ", substring = true) and hasAnyAncestor(isPopup()))[0].performScrollTo().performClick(); rule.waitForIdle(); shot("18-picked")
        assertEquals("menu closed", 0, rule.onAllNodes(isPopup()).fetchSemanticsNodes().size)
        rule.onNodeWithTag("pick run 2", useUnmergedTree = true).assert(hasAnyDescendant(hasText("Run 14", substring = true)))
        scroll("compare profile"); shot("19-profile")
        page().performScrollToNode(hasText("Where the two runs went")); Thread.sleep(4000); shot("20-run-map")
        // Survives the page being made again.
        rule.activityRule.scenario.recreate(); open(); rule.onAllNodesWithText("Sam", substring = true)[0].assertExists()
        page().performScrollToNode(hasAnyDescendant(hasText("From first lift")) or hasText("From first lift")); rule.onNodeWithText("From first lift").performClick()
        scroll("compare vertical"); shot("21-from-start")
        rule.onAllNodesWithText("+0:00").fetchSemanticsNodes()
    }

    @Test fun c_friendsTab() {
        tab("Days"); tab("Friends"); wait("Sam"); shot("30-friends")
        // Sent again: takes the place of the first. Through Share this time.
        val o = java.io.ByteArrayOutputStream(); SharedDay.write(o, friend(), "Sam", true)
        send(file(o.toByteArray(), "again.frostbyte"), Intent.ACTION_SEND); wait("Sam's ski day"); rule.onNodeWithText("Add and compare").performClick(); open()
        assertEquals(1, FriendStore.list(ctx).size)
        page().performScrollToIndex(0); rule.onNodeWithText("← Back").performClick(); wait("Open a file"); rule.onAllNodesWithText("Sam")[0].performClick(); open()
        rule.activity.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }; wait("Open a file")
        rule.onNodeWithText("Remove").performClick(); wait("Remove Sam"); rule.onAllNodesWithText("Remove").onLast().performClick(); wait("No friends' days yet"); shot("31-empty")
        assertTrue(FriendStore.list(ctx).isEmpty()); assertEquals(3, ids().size)
    }

    @Test fun d_badFiles() {
        send(file("hello".toByteArray(), "x.frostbyte")); wait("isn't a Frostbyte day"); shot("40-bad"); rule.onNodeWithText("OK").performClick()
        val o = java.io.ByteArrayOutputStream(); SharedDay.write(o, friend(), "Sam", true)
        send(file(o.toByteArray().copyOf(30_000), "y.frostbyte")); wait("damaged or cut off"); rule.onNodeWithText("OK").performClick()
        send(file(ByteArray(11_000_000), "z.frostbyte")); wait("too big"); rule.onNodeWithText("OK").performClick()
        // Another app pointing at this app's own files gets nowhere.
        rule.runOnUiThread { FriendStore.asked.value = Uri.fromFile(File(ctx.filesDir, "sessions/${ids().first()}/gps.csv")) }; wait("can't be opened from there"); rule.onNodeWithText("OK").performClick()
        assertTrue(FriendStore.list(ctx).isEmpty())
    }

    @Test fun e_twoOwnDays() {
        tab("Days"); tab("Yours"); val t = SessionStore.title(SessionStore.load(ctx, ids().first()).startMs); wait(t)
        rule.onAllNodesWithText(t, substring = true)[0].performClick(); wait("Top speed")
        rule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Compare")); rule.onNodeWithText("Compare").performClick()
        wait("Your days"); shot("50-picker")
        val other = SessionStore.title(SessionStore.load(ctx, ids()[1]).startMs); wait(other); rule.onAllNodesWithText(other, substring = true)[0].performClick()
        open(); Thread.sleep(5000); shot("51-own"); page().performScrollToNode(hasAnyDescendant(hasText("From first lift")) or hasText("From first lift")); rule.onNode(hasText("From first lift") and isSelected()).assertExists(); page().performScrollToIndex(0)
        rule.onAllNodesWithText("Change", substring = true)[1].performClick(); wait("Compare with"); rule.activity.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }; open()
        page().performScrollToIndex(0); rule.onNodeWithText("← Back").performClick(); wait("Top speed"); shot("52-back-on-day")
    }

    @Test fun f_bigDays() {
        val o = java.io.ByteArrayOutputStream(); val big = friend(5, days = 9, dense = true); var a = System.nanoTime(); SharedDay.write(o, big, "Big", true); log("big: ${big.summary.track.size} points, ${o.size() / 1000} kB, written in ${(System.nanoTime() - a) / 1_000_000} ms")
        a = System.nanoTime(); send(file(o.toByteArray(), "big.frostbyte")); wait("Big's ski day"); log("checked in ${(System.nanoTime() - a) / 1_000_000} ms")
        rule.onNodeWithText("Add and compare").performClick(); wait("Compare with"); shot("60-pick-yours")
        a = System.nanoTime(); rule.onAllNodesWithText("demo", substring = true)[1].performClick(); open(); log("compare page in ${(System.nanoTime() - a) / 1_000_000} ms")
        for (x in listOf("compare map", "compare vertical", "compare altitude", "compare speed", "compare time at speed", "pick run 1", "compare profile")) scroll(x)
        val rt = Runtime.getRuntime(); log("memory ${(rt.totalMemory() - rt.freeMemory()) / 1_000_000} of ${rt.maxMemory() / 1_000_000} MB")
        shot("61-big")
    }
}
