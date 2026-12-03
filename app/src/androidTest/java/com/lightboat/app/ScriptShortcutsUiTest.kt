package com.lightboat.app

import android.app.Dialog
import android.graphics.Rect
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.CheckBox
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import fi.iki.elonen.NanoHTTPD
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class ScriptShortcutsUiTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val configFile get() = File(context.filesDir, "config.json")
    private val preferences get() = context.getSharedPreferences("profile_ui", 0)
    private var backup: ByteArray? = null
    private var savedPreferences = emptyMap<String, Any?>()
    private lateinit var scenario: ActivityScenario<MainActivity>
    private lateinit var initial: AppConfig
    private val server = object : NanoHTTPD("127.0.0.1", 0) {
        override fun serve(session: IHTTPSession): Response = if (session.uri.endsWith(".js"))
            newFixedLengthResponse(Response.Status.OK, "application/javascript", "window.shortcutFixture = true;")
        else newFixedLengthResponse(Response.Status.OK, "text/html", "<!doctype html><title>Shortcut fixture</title><p>Ready</p>")
    }

    @Before fun setUp() {
        backup = configFile.takeIf(File::exists)?.readBytes()
        savedPreferences = preferences.all.toMap()
        preferences.edit().clear().commit()
        server.start()
        val base = "http://127.0.0.1:${server.listeningPort}"
        initial = AppConfig("p1", listOf(
            Profile("p1", "默认配置", "$base/", listOf(ProfileScript("s1")), favorite = true, note = "保留备注"),
            Profile("p2", "工作配置", "$base/work", listOf(ProfileScript("s2", false, true), ProfileScript("s1", false)), categoryId = "work"),
            Profile("p3", "无脚本配置", "$base/plain")
        ), mapOf("work" to "工作"), listOf(
            SharedScript("s1", "共享脚本", "$base/one.js"),
            SharedScript("s2", "第二脚本", "$base/two.js"),
            SharedScript("s3", "未引用脚本", "$base/three.js")
        ))
        launch(initial)
    }

    @After fun tearDown() {
        scenario.close()
        server.stop()
        backup?.let(configFile::writeBytes) ?: configFile.delete()
        preferences.edit().clear().apply {
            savedPreferences.forEach { (key, value) -> when (value) {
                is String -> putString(key, value)
                is Boolean -> putBoolean(key, value)
            } }
        }.commit()
    }

    @Test fun cardShortcutSavesOnlyTargetReferencesAndKeepsCurrentPage() {
        var webView: Any? = null
        scenario.onActivity { webView = field(it, "webView"); assertNotNull(webView) }
        tapCard(1)
        withLibraryRow(1) { it.findViewById<CheckBox>(R.id.chooseLibraryScript).performClick() } // Remove s1.
        withLibraryRow(3) { it.findViewById<CheckBox>(R.id.chooseLibraryScript).performClick() } // Add s3.
        scenario.onActivity { dialog(it).findViewById<View>(R.id.saveLibrary)!!.performClick() }
        waitFor { load().profiles[1].scripts == listOf(ProfileScript("s2", false, true), ProfileScript("s3")) }
        val expected = initial.copy(profiles = initial.profiles.map {
            if (it.id == "p2") it.copy(scripts = listOf(ProfileScript("s2", false, true), ProfileScript("s3"))) else it
        })
        assertEquals(expected, load())
        scenario.onActivity { assertSame("Saving references must not reload the current page", webView, field(it, "webView")) }
        scenario.recreate()
        assertEquals(expected, load())
    }

    @Test fun emptyCardCanAssociateAndRemoveAllScripts() {
        tapCard(2)
        withLibraryRow(2) { it.findViewById<CheckBox>(R.id.chooseLibraryScript).performClick() }
        scenario.onActivity { dialog(it).findViewById<View>(R.id.saveLibrary)!!.performClick() }
        waitFor { load().profiles[2].scripts == listOf(ProfileScript("s2")) }
        tapCard(2)
        withLibraryRow(2) { it.findViewById<CheckBox>(R.id.chooseLibraryScript).performClick() }
        scenario.onActivity { dialog(it).findViewById<View>(R.id.saveLibrary)!!.performClick() }
        waitFor { load() == initial }
    }

    @Test fun cancelAndBackDiscardShortcutChanges() {
        for (useBack in listOf(false, true)) {
            tapCard(0)
            withLibraryRow(2) { it.findViewById<CheckBox>(R.id.chooseLibraryScript).performClick() }
            if (useBack) instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            else scenario.onActivity { dialog(it).findViewById<View>(R.id.cancelLibrary)!!.performClick() }
            instrumentation.waitForIdleSync()
            assertEquals(initial, load())
        }
    }

    @Test fun usageBadgeShowsEnabledAndDisabledSavedProfilesWithoutChangingSelection() {
        tapCard(2)
        withLibraryRow(1) { row ->
            assertFalse(row.findViewById<CheckBox>(R.id.chooseLibraryScript).isChecked)
            row.findViewById<View>(R.id.libraryScriptUsageTarget).performClick()
        }
        waitFor { node("referencesTitle") != null }
        assertEquals(setOf("默认配置", "工作配置"), visibleTexts("referenceName").toSet())
        assertEquals(setOf("启用", "已停用"), visibleTexts("referenceState").toSet())
        assertEquals(setOf("未分类", "工作"), visibleTexts("referenceCategory").toSet())
        capture("script-references")
        click("closeReferences")
        withLibraryRow(1) { assertFalse(it.findViewById<CheckBox>(R.id.chooseLibraryScript).isChecked) }
        scenario.onActivity { dialog(it).findViewById<View>(R.id.saveLibrary)!!.performClick() }
        assertEquals(initial, load())
    }

    @Test fun zeroReferenceBadgeShowsEmptyStateAndReturnsToLibrary() {
        scenario.onActivity { activity ->
            MainActivity::class.java.getDeclaredMethod("showScriptLibrary").apply { isAccessible = true }.invoke(activity)
        }
        withLibraryRow(3) { it.findViewById<View>(R.id.libraryScriptUsageTarget).performClick() }
        waitFor { node("emptyReferences")?.isVisibleToUser == true }
        assertTrue(visibleTexts("referenceName").isEmpty())
        click("closeReferences")
        waitFor { node("libraryTitle") != null }
        assertEquals(initial, load())
    }

    @Test fun longReferenceListScrollsAndCloseRemainsVisible() {
        scenario.close()
        val config = initial.copy(profiles = (1..50).map { index ->
            Profile("many-$index", "引用配置 $index 名称较长的测试", initial.profiles[0].url,
                listOf(ProfileScript("s1", index % 2 == 0)))
        }, defaultProfileId = "many-1")
        launch(config)
        tapCard(0)
        withLibraryRow(1) { it.findViewById<View>(R.id.libraryScriptUsageTarget).performClick() }
        waitFor { node("referencesList") != null }
        assertFullyVisible("closeReferences")
        capture("script-references-long")
        scenario.onActivity { activity ->
            val child = field(dialog(activity), "editor") as Dialog
            child.findViewById<RecyclerView>(R.id.referencesList)!!.scrollToPosition(49)
        }
        waitFor { visibleTexts("referenceName").any { it.startsWith("引用配置 50 ") } }
        assertFullyVisible("closeReferences")
        click("closeReferences")
        scenario.onActivity { dialog(it).findViewById<View>(R.id.cancelLibrary)!!.performClick() }
        assertEquals(config, load())
    }

    @Test fun batchFromMoreMenuSavesRelationshipsAtomicallyAndKeepsTheCurrentPage() {
        var webView: Any? = null
        scenario.onActivity { webView = field(it, "webView"); assertNotNull(webView) }
        openBatchFromMenu(1)
        withAssociationRow(1) { it.findViewById<CheckBox>(R.id.associateProfile).performClick() }
        withAssociationRow(3) { it.findViewById<CheckBox>(R.id.associateProfile).performClick() }
        capture("script-batch-association")
        click("saveAssociations")
        val expected = initial.associateScript("s1", setOf("p2", "p3"))
        waitFor { load() == expected }
        assertEquals(listOf(ProfileScript("s2", false, true), ProfileScript("s1", false)), load().profiles[1].scripts)
        scenario.onActivity {
            assertSame(webView, field(it, "webView"))
            assertNull(field(it, "nativeDialog"))
        }
        scenario.recreate()
        assertEquals(expected, load())
    }

    @Test fun batchFromReferencesAndBackDiscardChanges() {
        for (back in listOf(false, true)) {
            openLibraryManager()
            withLibraryRow(3) { it.findViewById<View>(R.id.libraryScriptUsageTarget).performClick() }
            click("manageReferences")
            withAssociationHeader { it.findViewById<View>(R.id.selectVisibleAssociations).performClick() }
            if (back) instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK) else click("cancelAssociations")
            waitFor { node("libraryTitle") != null }
            assertEquals(initial, load())
            scenario.onActivity { dialog(it).findViewById<View>(R.id.cancelLibrary)!!.performClick() }
        }
    }

    @Test fun batchFilteringAndSelectAllOnlyChangeVisibleResults() {
        openBatchFromMenu(1)
        withAssociationHeader { it.findViewById<android.widget.EditText>(R.id.associationSearch).setText("工作") }
        withAssociationHeader { it.findViewById<View>(R.id.selectVisibleAssociations).performClick() }
        withAssociationHeader {
            it.findViewById<android.widget.EditText>(R.id.associationSearch).text.clear()
            it.findViewById<View>(R.id.associationCategory).performClick()
        }
        clickText("未分类")
        withAssociationHeader { it.findViewById<View>(R.id.selectVisibleAssociations).performClick() }
        withAssociationHeader { it.findViewById<android.widget.EditText>(R.id.associationSearch).setText("没有任何结果") }
        withAssociationHeader { assertFalse(it.findViewById<View>(R.id.selectVisibleAssociations).isEnabled) }
        assertEquals("已选 2 / 共 3 个配置", node("associationSelected")!!.text.toString())
        click("saveAssociations")
        waitFor { load() == initial.associateScript("s1", setOf("p1", "p3")) }
    }

    @Test fun batchSelectAllSkipsFullProfilesAndSavesTheEligibleOnes() {
        scenario.close()
        val extras = (1..16).map { SharedScript("full-$it", "Full $it", "${initial.profiles[0].url}$it.js") }
        val config = initial.copy(scriptLibrary = initial.scriptLibrary + extras, profiles = initial.profiles +
            Profile("full", "脚本已满", initial.profiles[0].url, extras.map { ProfileScript(it.id) }))
        launch(config)
        openBatchFromMenu(3)
        withAssociationRow(4) {
            assertFalse(it.findViewById<View>(R.id.associateProfile).isEnabled)
            assertEquals("已达 16 个脚本上限", it.findViewById<TextView>(R.id.associationState).text.toString())
        }
        withAssociationHeader { it.findViewById<View>(R.id.selectVisibleAssociations).performClick() }
        click("saveAssociations")
        waitFor { load() == config.associateScript("s3", setOf("p1", "p2", "p3")) }
        assertEquals(config.profiles.last(), load().profiles.last())
    }

    @Test fun batchLongListKeepsSaveActionsVisibleAndSupportsSearchWithKeyboard() {
        scenario.close()
        val config = initial.copy(defaultProfileId = "many-1", profiles = (1..50).map { index ->
            Profile("many-$index", "配置 $index 名称较长", initial.profiles[0].url)
        })
        launch(config)
        openBatchFromMenu(1)
        waitFor { batchActionsVisible() }
        capture("script-batch-long")
        withAssociationRow(50) { it.findViewById<CheckBox>(R.id.associateProfile).performClick() }
        assertTrue(batchActionsVisible())
        withAssociationHeader { root ->
            val search = root.findViewById<android.widget.EditText>(R.id.associationSearch)
            search.setText("配置 50 ")
            search.requestRectangleOnScreen(Rect(0, 0, search.width, search.height), true)
        }
        instrumentation.waitForIdleSync()
        withAssociationHeader { root ->
            val search = root.findViewById<android.widget.EditText>(R.id.associationSearch)
            search.requestFocus()
            search.post {
                (search.context.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                    .showSoftInput(search, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
            }
        }
        waitFor {
            var shown = false
            scenario.onActivity {
                val child = field(dialog(it), "editor") as Dialog
                shown = androidx.core.view.ViewCompat.getRootWindowInsets(child.window!!.decorView)
                    ?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) == true
            }
            shown
        }
        instrumentation.waitForIdleSync()
        waitFor { batchActionsVisible() }
        SystemClock.sleep(300) // Let the IME animation settle before checking the final visible frame.
        assertTrue(batchActionsVisible())
        capture("script-batch-keyboard")
        withAssociationHeader { it.findViewById<android.widget.EditText>(R.id.associationSearch).onEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_DONE) }
        click("saveAssociations")
        waitFor { load() == config.associateScript("s1", setOf("many-50")) }
    }

    @Test fun batchSaveIncludesANewLibraryScriptAndItsProfileAssociations() {
        openLibraryManager()
        scenario.onActivity { dialog(it).findViewById<View>(R.id.newLibraryScript)!!.performClick() }
        scenario.onActivity { activity ->
            val editor = field(dialog(activity), "editor") as Dialog
            editor.findViewById<android.widget.EditText>(R.id.libraryNameInput)!!.setText("新增脚本")
            editor.findViewById<android.widget.EditText>(R.id.libraryUrlInput)!!.setText("${initial.profiles[0].url}new.js")
            editor.findViewById<View>(android.R.id.button1)!!.performClick()
        }
        assertEquals(initial, load())
        withLibraryRow(4) { it.findViewById<View>(R.id.libraryMore).performClick() }
        clickText("批量关联配置")
        withAssociationHeader { it.findViewById<View>(R.id.selectVisibleAssociations).performClick() }
        click("saveAssociations")
        waitFor { load().scriptLibrary.size == 4 }
        val saved = load()
        val script = saved.scriptLibrary.single { it.name == "新增脚本" }
        assertEquals(initial.upsertScript(script).associateScript(script.id, setOf("p1", "p2", "p3")), saved)
    }

    private fun openLibraryManager() = scenario.onActivity { activity ->
        MainActivity::class.java.getDeclaredMethod("showScriptLibrary").apply { isAccessible = true }.invoke(activity)
    }

    private fun openBatchFromMenu(position: Int) {
        openLibraryManager()
        withLibraryRow(position) { it.findViewById<View>(R.id.libraryMore).performClick() }
        clickText("批量关联配置")
        waitFor { node("associationTitle") != null }
    }

    private fun withAssociationHeader(action: (View) -> Unit) {
        withAssociationRow(0) { }
        scenario.onActivity { action((field(dialog(it), "editor") as Dialog).window!!.decorView) }
        instrumentation.waitForIdleSync()
    }

    private fun batchActionsVisible(): Boolean {
        var visible = false
        scenario.onActivity { activity ->
            val child = field(dialog(activity), "editor") as Dialog
            val frame = Rect().also(child.window!!.decorView::getWindowVisibleDisplayFrame)
            visible = listOf(R.id.saveAssociations, R.id.cancelAssociations).all { id ->
                val view = child.findViewById<TextView>(id)!!
                val origin = IntArray(2).also(view::getLocationOnScreen)
                val bounds = Rect(origin[0], origin[1], origin[0] + view.width, origin[1] + view.height)
                val clipped = Rect()
                frame.contains(bounds) && view.getGlobalVisibleRect(clipped) && clipped.height() == view.height &&
                    view.layout.height <= view.height - view.compoundPaddingTop - view.compoundPaddingBottom
            }
            val keyboard = androidx.core.view.ViewCompat.getRootWindowInsets(child.window!!.decorView)
                ?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) == true
            if (keyboard) {
                val input = child.findViewById<View>(R.id.associationSearch)!!
                val bounds = Rect()
                visible = visible && input.getGlobalVisibleRect(bounds) && bounds.height() == input.height
            }
        }
        return visible
    }

    private fun withAssociationRow(position: Int, action: (View) -> Unit) {
        waitFor {
            var ready = false
            scenario.onActivity { activity ->
                val child = field(dialog(activity), "editor") as Dialog
                val list = child.findViewById<RecyclerView>(R.id.associationList)!!
                ready = list.findViewHolderForAdapterPosition(position) != null
                if (!ready) list.scrollToPosition(position)
            }
            ready
        }
        scenario.onActivity { activity ->
            val child = field(dialog(activity), "editor") as Dialog
            action(child.findViewById<RecyclerView>(R.id.associationList)!!.findViewHolderForAdapterPosition(position)!!.itemView)
        }
        instrumentation.waitForIdleSync()
    }

    private fun clickText(text: String) {
        waitFor {
            var item = instrumentation.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText(text)
                ?.firstOrNull { it.isVisibleToUser && it.text?.toString() == text }
            while (item != null && !item.isClickable) item = item.parent
            item?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK) == true
        }
        instrumentation.waitForIdleSync()
    }

    private fun launch(config: AppConfig) {
        ConfigStore(context, AppConfig.DEFAULT_USER_AGENT).save(config)
        scenario = launchConfiguredActivity()
        if (config.defaultProfile != null) waitFor {
            var ready = false
            scenario.onActivity { ready = it.findViewById<View>(R.id.menuLayer).isShown }
            ready
        }
        scenario.onActivity { MainActivity::class.java.getDeclaredMethod("showProfiles").apply { isAccessible = true }.invoke(it) }
        waitFor { var ready = false; scenario.onActivity { ready = it.findViewById<RecyclerView>(R.id.profilesList).findViewHolderForAdapterPosition(0) != null }; ready }
    }

    private fun tapCard(index: Int) {
        instrumentation.waitForIdleSync()
        waitFor {
            var ready = false
            scenario.onActivity {
                val list = it.findViewById<RecyclerView>(R.id.profilesList)
                ready = list.findViewHolderForAdapterPosition(index) != null
                if (!ready) (list.layoutManager as androidx.recyclerview.widget.LinearLayoutManager).scrollToPositionWithOffset(index, 0)
            }
            ready
        }
        scenario.onActivity { activity ->
            val view = activity.findViewById<RecyclerView>(R.id.profilesList).findViewHolderForAdapterPosition(index)!!.itemView.findViewById<View>(R.id.profileScriptBadge)
            view.requestRectangleOnScreen(Rect(0, 0, view.width, view.height), true)
        }
        instrumentation.waitForIdleSync()
        var x = 0f; var y = 0f
        scenario.onActivity { activity ->
            val view = activity.findViewById<RecyclerView>(R.id.profilesList).findViewHolderForAdapterPosition(index)!!.itemView.findViewById<View>(R.id.profileScriptBadge)
            assertTrue(view.height >= (48 * activity.resources.displayMetrics.density).toInt())
            val bounds = Rect()
            assertTrue(view.getGlobalVisibleRect(bounds))
            assertEquals(view.height, bounds.height())
            x = bounds.exactCenterX(); y = bounds.exactCenterY()
        }
        val start = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, x, y, 0)
            instrumentation.sendPointerSync(event); event.recycle()
        }
        waitFor { node("libraryTitle")?.text?.toString() == "关联脚本" }
        capture("script-shortcut")
    }

    private fun withLibraryRow(position: Int, action: (View) -> Unit) {
        scenario.onActivity { dialog(it).findViewById<RecyclerView>(R.id.libraryList)!!.scrollToPosition(position) }
        waitFor {
            var ready = false
            scenario.onActivity { ready = dialog(it).findViewById<RecyclerView>(R.id.libraryList)!!.findViewHolderForAdapterPosition(position) != null }
            ready
        }
        scenario.onActivity { action(dialog(it).findViewById<RecyclerView>(R.id.libraryList)!!.findViewHolderForAdapterPosition(position)!!.itemView) }
        instrumentation.waitForIdleSync()
    }

    private fun assertFullyVisible(id: String) {
        val bounds = Rect().also(node(id)!!::getBoundsInScreen)
        assertTrue(bounds.height() > 0)
        val screen = Rect().also(instrumentation.uiAutomation.rootInActiveWindow!!::getBoundsInScreen)
        assertTrue("$id is clipped: $bounds in $screen", screen.contains(bounds))
    }
    private fun visibleTexts(id: String) = instrumentation.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByViewId("${context.packageName}:id/$id")
        .orEmpty().filter { it.isVisibleToUser }.map { it.text.toString() }
    private fun node(id: String) = instrumentation.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByViewId("${context.packageName}:id/$id")?.firstOrNull { it.isVisibleToUser }
    private fun click(id: String) { waitFor { node(id)?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK) == true }; instrumentation.waitForIdleSync() }
    private fun field(target: Any, name: String): Any? = target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)
    private fun dialog(activity: MainActivity) = field(activity, "nativeDialog") as Dialog
    private fun load() = ConfigStore(context, AppConfig.DEFAULT_USER_AGENT).load()
    private fun capture(name: String) {
        if (InstrumentationRegistry.getArguments().getString("captureUi") != "true") return
        instrumentation.waitForIdleSync()
        SystemClock.sleep(150)
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: return
        File(context.getExternalFilesDir(null), "$name.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }
    private fun waitFor(check: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (SystemClock.elapsedRealtime() < deadline) { if (check()) return; SystemClock.sleep(50) }
        fail("Script shortcuts did not reach the expected state")
    }
}
