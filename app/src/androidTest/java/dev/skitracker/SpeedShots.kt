package dev.skitracker

import android.graphics.Bitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Rule
import org.junit.Test
import java.io.File

class SpeedShots {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun shot(name: String) {
        rule.waitForIdle(); Thread.sleep(500)
        val b = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() ?: return
        val dir = File(ctx.getExternalFilesDir(null), "shots").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 90, it) }
    }

    private fun day(name: String, imperial: Boolean, no: Int) {
        Units.save(ctx, imperial)
        if (SessionStore.list(ctx).isEmpty()) SessionStore.addDemoSeason(ctx, 5)
        rule.activityRule.scenario.recreate(); rule.waitForIdle()
        rule.onNodeWithText("Days").performClick()
        val t = SessionStore.title(SessionStore.load(ctx, SessionStore.list(ctx)[no]).startMs)
        rule.waitUntil(60_000) { rule.onAllNodesWithText(t, substring = true).fetchSemanticsNodes().isNotEmpty() }
        rule.onAllNodesWithText(t, substring = true)[0].performClick()
        rule.waitUntil(60_000) { rule.onAllNodesWithTag("altitude").fetchSemanticsNodes().isNotEmpty() }
        val list = rule.onAllNodes(hasScrollToNodeAction())[0]
        list.performScrollToNode(hasText("AFTER")); shot(name)
        list.performScrollToNode(hasText("ONE RUN")); rule.waitForIdle()
        repeat(3) { i -> list.performTouchInput { swipeDown(startY = centerY, endY = centerY + 350, durationMillis = 1500) }; shot("$name-up$i") }
    }

    @Test fun mph() = day("mph", true, 0)
    @Test fun mph2() = day("mph2", true, 2)
    @Test fun kmh() = day("kmh", false, 0)
}
