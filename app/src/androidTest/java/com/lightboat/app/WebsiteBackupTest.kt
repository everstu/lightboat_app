package com.lightboat.app

import android.os.SystemClock
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.lightboat.app.backup.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Actual Chromium storage export -> replace device data -> restore, with no website JS on restore. */
@RunWith(AndroidJUnit4::class)
class WebsiteBackupTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val server = MockWebServer()
    private val frameServer = MockWebServer()
    private val requests = java.util.Collections.synchronizedList(mutableListOf<String>())
    private var scenario: ActivityScenario<MainActivity>? = null
    private var savedConfig: ByteArray? = null
    private lateinit var work: File
    private val options = BackupOptions(false, false, true, true)
    private val origin get() = WebsiteDataFormat.origin(server.url("/").toString())!!
    private val frameOrigin get() = WebsiteDataFormat.origin(frameServer.url("/").toString())!!

    @Before fun setUp() {
        savedConfig = File(context.filesDir, "config.json").takeIf { it.exists() }?.readBytes()
        work = File(context.cacheDir, "website-test-${UUID.randomUUID()}").apply { mkdirs() }
        frameServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setBody("<!doctype html><script>localStorage.setItem('frame-rule', 'iframe-original');</script>")
        }
        frameServer.start()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests.add(request.path.orEmpty())
                return when (request.path) {
                "/start" -> MockResponse().setResponseCode(302).addHeader("Location", "/account/page")
                "/worker.js" -> MockResponse().addHeader("Content-Type", "application/javascript").setBody("""
                    self.addEventListener('install', e => e.waitUntil(self.skipWaiting()));
                    self.addEventListener('activate', e => e.waitUntil(self.clients.claim()));
                    self.addEventListener('fetch', e => {
                        if (e.request.mode === 'navigate') e.respondWith(new Response('<script>localStorage.setItem("worker-ran","yes");</script>',{headers:{'Content-Type':'text/html'}}));
                    });
                """)
                else -> MockResponse().addHeader("Set-Cookie", "session=old-device; Path=/account; HttpOnly; SameSite=Lax")
                    .setBody("<!doctype html><html><body>Backup fixture<iframe src=\"$frameOrigin/frame\"></iframe></body></html>")
            }
            }
        }
        server.start()
        ConfigStore(context, AppConfig.DEFAULT_USER_AGENT).save(AppConfig.EMPTY.upsert(Profile("website-backup", "网站备份", "$origin/start")))
    }
    @After fun tearDown() {
        scenario?.close()
        // Dedicated emulator fixtures only. Clear the two origins created by this test.
        for (url in listOf(origin, frameOrigin)) runCatching { page(url, "localStorage.clear(); Promise.all([Promise.resolve().then(()=>navigator.serviceWorker.getRegistrations()).then(list=>Promise.all(list.map(r=>r.unregister()))).catch(()=>{}), indexedDB.databases().then(async list => { for (const row of list) await new Promise((r,j) => { const q=indexedDB.deleteDatabase(row.name);q.onsuccess=r;q.onerror=j; }); })]).finally(()=>{window.fixtureDone=true;});") }
        savedConfig?.let { File(context.filesDir, "config.json").writeBytes(it) } ?: File(context.filesDir, "config.json").delete()
        work.deleteRecursively(); server.shutdown(); frameServer.shutdown()
    }

    @Test fun portableBackupRestoresSiteRulesIndexedDbBinaryIndexesAndHttpOnlyCookiesAcrossOrigins() {
        launchAndSeed()
        val repository = BackupRepository(context, AppConfig.DEFAULT_USER_AGENT)
        val zip = File(work, "backup.zip")
        val info = repository.create(zip, work, options)
        assertEquals(options, info.options)
        val opened = repository.open(zip, File(work, "opened"))
        val index = WebsiteDataFormat.index(File(opened.directory, "website-data"))
        val origins = index.getJSONArray("origins")
        assertTrue(index.toString(), (0 until origins.length()).any { origins.getString(it) == frameOrigin })
        page(origin, "localStorage.setItem('custom-rule','new-device'); indexedDB.deleteDatabase('fixture').onsuccess=()=>{window.fixtureDone=true;};")
        page(frameOrigin, "localStorage.setItem('frame-rule','wrong'); window.fixtureDone=true;")
        cookie("$origin/account/", "session=new-device; Path=/account; HttpOnly; SameSite=Lax")
        repository.restore(opened, options)
        assertRestored()
        val cookie = CookieManager.getInstance().getCookie("$origin/account/")
        assertTrue(cookie.orEmpty(), cookie.orEmpty().contains("session=old-device"))
        assertFalse(CookieManager.getInstance().getCookie("$origin/").orEmpty().contains("session="))
        assertEquals("\"iframe-original\"", page(frameOrigin, "window.fixtureDone=true;", "localStorage.getItem('frame-rule')"))
        assertTrue(CookieManager.getInstance().getCookie("$origin/account/").orEmpty().contains("old-device"))
    }

    @Test fun deselectingWebsiteDataPreservesNewDeviceStorageWhileRestoringCookies() {
        launchAndSeed()
        val repository = BackupRepository(context, AppConfig.DEFAULT_USER_AGENT)
        val zip = File(work, "backup.zip")
        repository.create(zip, work, options)
        page(origin, "localStorage.setItem('custom-rule','keep-new-device'); window.fixtureDone=true;")
        cookie("$origin/account/", "session=new-device; Path=/account; HttpOnly; SameSite=Lax")
        repository.restore(repository.open(zip, File(work, "opened")), BackupOptions(false, false, false, true))
        assertEquals("\"keep-new-device\"", page(origin, "window.fixtureDone=true;", "localStorage.getItem('custom-rule')"))
        assertTrue(CookieManager.getInstance().getCookie("$origin/account/").orEmpty().contains("session=old-device"))
    }

    @Test fun unsupportedRecordRollsBackWebsiteAndConfigurationAfterPartialImport() {
        launchAndSeed()
        val repository = BackupRepository(context, AppConfig.DEFAULT_USER_AGENT)
        val zip = File(work, "backup.zip")
        repository.create(zip, work, options)
        val opened = repository.open(zip, File(work, "opened"))
        val file = File(opened.directory, "website-data/${WebsiteDataFormat.fileName(origin)}")
        // Simulate a late decode failure after valid records have already changed localStorage.
        val value = JSONObject().put("root", org.json.JSONArray(listOf("ref", 999))).put("nodes", org.json.JSONArray())
        val bad = JSONObject().put("type", "record").put("database", "fixture").put("store", "rules").put("key", value).put("value", value)
        file.writeText(file.readText().substringBeforeLast("{\"type\":\"end\"}") + bad.toString() + "\n{\"type\":\"end\"}\n")
        page(origin, "localStorage.setItem('custom-rule','before-failed-restore'); window.fixtureDone=true;")
        assertThrows(Exception::class.java) { repository.restore(opened, options) }
        assertEquals("\"before-failed-restore\"", page(origin, "window.fixtureDone=true;", "localStorage.getItem('custom-rule')"))
        assertFalse(BackupTransaction.requiresRecovery(context.filesDir))
    }

    @Test fun websiteServiceWorkersAndNetworkCannotReplaceOfflineBackupDocuments() {
        launchAndSeed(true)
        val before = requests.size
        val repository = BackupRepository(context, AppConfig.DEFAULT_USER_AGENT)
        val zip = File(work, "offline.zip")
        repository.create(zip, work, BackupOptions(false, false, true, false))
        val opened = repository.open(zip, File(work, "offline-opened"))
        repository.restore(opened)
        assertEquals("null", page(origin, "window.fixtureDone=true;", "localStorage.getItem('worker-ran')"))
        assertEquals(requests.drop(before).toString(), before, requests.size)
    }

    private fun launchAndSeed(worker: Boolean = false) {
        scenario = ActivityScenario.launch(MainActivity::class.java)
        waitFor { var found = false; scenario!!.onActivity { found = browser(it) != null }; found }
        waitFor { evalMain("location.pathname === '/account/page' && document.readyState === 'complete'") == "true" }
        val seed = """(async()=>{
            localStorage.setItem('custom-rule', 'example.com##.advert 中文😀');
            localStorage.setItem('fixture-large', '规则😀'.repeat(30000));
            const q=indexedDB.open('fixture',7);
            q.onupgradeneeded=()=>{const s=q.result.createObjectStore('rules',{keyPath:'id',autoIncrement:true});s.createIndex('byName','name',{unique:true});};
            const db=await new Promise((r,j)=>{q.onsuccess=()=>r(q.result);q.onerror=()=>j(q.error);});
            const tx=db.transaction('rules','readwrite');
            tx.objectStore('rules').put({id:4,name:'custom', date:new Date('2026-11-17T00:00:00Z'), bytes:new Uint8Array([7,8,9]), blob:new Blob(['blob-rule']), map:new Map([['host','example.com']])});
            tx.objectStore('rules').put({id:100,name:'deleted'});tx.objectStore('rules').delete(100);
            await new Promise((r,j)=>{tx.oncomplete=r;tx.onabort=j;});db.close();
            if ($worker) { await navigator.serviceWorker.register('/worker.js'); await navigator.serviceWorker.ready; }
            window.fixtureDone=true;
        })().catch(e=>{window.fixtureError=String(e);window.fixtureDone=true;});"""
        evalMain(seed)
        waitFor { evalMain("window.fixtureDone === true") == "true" }
        assertEquals("null", evalMain("window.fixtureError || null"))
        waitFor { WebsiteOrigins.origins(context).contains(frameOrigin) }
        scenario!!.onActivity { activity -> MainActivity::class.java.getDeclaredMethod("prepareBackupData").apply { isAccessible = true }.invoke(activity) }
        scenario!!.close(); scenario = null
    }
    private fun assertRestored() {
        val result = page(origin, """(async()=>{
            const q=indexedDB.open('fixture');const db=await new Promise((r,j)=>{q.onsuccess=()=>r(q.result);q.onerror=j;});
            const tx=db.transaction('rules','readwrite');const store=tx.objectStore('rules');const req=store.get(4);
            const value=await new Promise((r,j)=>{req.onsuccess=()=>r(req.result);req.onerror=j;});
            const add=store.add({name:'next'});const next=await new Promise((r,j)=>{add.onsuccess=()=>r(add.result);add.onerror=j;});store.delete(next);
            window.fixtureResult={version:db.version,keyPath:store.keyPath,auto:store.autoIncrement,index:store.index('byName').unique,
                next,
                rule:localStorage.getItem('custom-rule'),large:localStorage.getItem('fixture-large').length,
                date:value.date.toISOString(),bytes:Array.from(value.bytes),blob:await value.blob.text(),map:value.map.get('host'),
                cookie:document.cookie};db.close();window.fixtureDone=true;
        })().catch(e=>{window.fixtureResult={error:String(e)};window.fixtureDone=true;});""", "JSON.stringify(window.fixtureResult)")
        val data = JSONObject(org.json.JSONArray("[$result]").getString(0))
        assertEquals(data.toString(), 7, data.getInt("version"))
        assertEquals("id", data.getString("keyPath")); assertTrue(data.getBoolean("auto")); assertTrue(data.getBoolean("index"))
        assertEquals(101, data.getInt("next"))
        assertEquals("example.com##.advert 中文😀", data.getString("rule"))
        assertEquals(120000, data.getInt("large"))
        assertEquals("2026-11-17T00:00:00.000Z", data.getString("date"))
        assertEquals("[7,8,9]", data.getJSONArray("bytes").toString())
        assertEquals("blob-rule", data.getString("blob")); assertEquals("example.com", data.getString("map"))
        assertFalse(data.getString("cookie").contains("session="))
    }
    private fun browser(activity: MainActivity): WebView? {
        val container = activity.findViewById<FrameLayout>(R.id.webContainer)
        return (0 until container.childCount).map { container.getChildAt(it) }.filterIsInstance<WebView>().firstOrNull()
    }
    private fun evalMain(js: String): String {
        val done = CountDownLatch(1); var result = "null"
        scenario!!.onActivity { browser(it)?.evaluateJavascript(js) { text -> result = text; done.countDown() } ?: done.countDown() }
        assertTrue(done.await(5, TimeUnit.SECONDS)); return result
    }
    private fun page(origin: String, seed: String, expression: String = "true"): String {
        val ready = CountDownLatch(1); lateinit var view: WebView
        instrumentation.runOnMainSync { view = WebView(context).apply {
            settings.javaScriptEnabled = true; settings.domStorageEnabled = true
            webViewClient = object : WebViewClient() { override fun onPageFinished(view: WebView, url: String?) { ready.countDown() } }
            loadDataWithBaseURL("$origin/", "<!doctype html><link rel=\"icon\" href=\"data:,\"><body>offline fixture</body>", "text/html", "UTF-8", null)
        } }
        fun eval(js: String): String { val done = CountDownLatch(1); var result = "null"
            instrumentation.runOnMainSync { view.evaluateJavascript(js) { result = it; done.countDown() } }
            assertTrue(done.await(5, TimeUnit.SECONDS)); return result }
        try {
            assertTrue(ready.await(10, TimeUnit.SECONDS)); eval(seed)
            waitFor { eval("window.fixtureDone===true") == "true" }
            return eval(expression)
        } finally { instrumentation.runOnMainSync { view.destroy() } }
    }
    private fun cookie(url: String, value: String) {
        val done = CountDownLatch(1)
        instrumentation.runOnMainSync { CookieManager.getInstance().setCookie(url, value) { done.countDown() } }
        assertTrue(done.await(5, TimeUnit.SECONDS))
    }
    private fun waitFor(check: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 20000
        while (SystemClock.elapsedRealtime() < end) { if (check()) return; SystemClock.sleep(50) }
        fail("Timed out waiting for actual WebView storage")
    }
}
