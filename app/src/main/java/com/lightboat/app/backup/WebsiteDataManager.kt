package com.lightboat.app.backup

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.CookieManagerCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** All public operations run on a worker. Only the isolated WebView runs on the UI thread. */
internal class WebsiteDataManager(context: Context) : WebsiteRestore {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())

    private fun <T> ui(work: () -> T): T {
        check(Looper.myLooper() != Looper.getMainLooper()) { "网站备份必须在后台运行" }
        val task = FutureTask(work)
        main.post(task)
        return task.get(30, TimeUnit.SECONDS)
    }
    private fun await(done: CountDownLatch) { check(done.await(120, TimeUnit.SECONDS)) { "网站数据操作超时，请关闭其他网页后重试" } }

    private fun origins(extra: Collection<String>): Set<String> {
        val result = LinkedHashSet(WebsiteOrigins.origins(app))
        extra.mapNotNullTo(result, WebsiteDataFormat::origin)
        val done = CountDownLatch(1)
        ui { WebStorage.getInstance().getOrigins { origins ->
            synchronized(result) { origins.keys.mapNotNullTo(result) { WebsiteDataFormat.origin(it.toString()) } }
            done.countDown()
        } }
        await(done)
        return synchronized(result) { result.toSet() }
    }

    @SuppressLint("RequiresFeature")
    private fun cookies(urls: Collection<String>): JSONArray {
        check(WebViewFeature.isFeatureSupported(WebViewFeature.GET_COOKIE_INFO)) {
            "当前系统 WebView 不支持完整读取 Cookie，请更新 WebView 或取消勾选网站 Cookie"
        }
        val seen = mutableSetOf<String>()
        val result = JSONArray()
        val manager = CookieManager.getInstance()
        for (url in urls.sorted()) for (value in CookieManagerCompat.getCookieInfo(manager, url)) {
            // A partitioned cookie is tied to its top-level site, which this API does not expose.
            check(!Regex("(?i)(?:^|;)\\s*partitioned(?:;|$)").containsMatchIn(value)) {
                "网站包含当前 WebView 无法移植的分区 Cookie，可取消 Cookie 选项后备份其他数据"
            }
            val identity = cookieIdentity(url, value)
            if (seen.add(identity)) result.put(JSONObject().put("url", url).put("value", value))
            check(result.length() <= 20000) { "网站 Cookie 数量超过备份上限" }
        }
        return result
    }

    fun snapshot(directory: File, options: BackupOptions, extra: Collection<String> = emptyList()) {
        check(directory.mkdirs()) { "无法创建网站备份目录" }
        val discovered = origins(extra)
        val urls = WebsiteOrigins.urls(app) + extra.mapNotNull(WebsiteDataFormat::cookieUrl) + discovered.map { "$it/" }
        val origins = if (options.websiteData) discovered.sorted() else emptyList()
        require(origins.size <= WebsiteDataFormat.MAX_ORIGINS && urls.size <= 20000) { "网站来源数量超过备份上限" }
        val savedCookies = if (options.cookies) cookies(urls) else JSONArray()
        var total = 0L
        for (origin in origins) {
            val file = File(directory, WebsiteDataFormat.fileName(origin))
            operate(origin, "export", file)
            total += file.length()
            require(total <= WebsiteDataFormat.MAX_TOTAL_BYTES) { "网站数据合计超过 256 MiB" }
        }
        val index = JSONObject().put("version", 1).put("origins", JSONArray(origins)).put("urls", JSONArray(urls.toList()))
            .put("cookies", savedCookies).put("websiteData", options.websiteData).put("cookieData", options.cookies)
        BackupTransaction.atomicWrite(File(directory, "index.json"), index.toString())
        WebsiteDataFormat.validate(directory, options)
    }

    override fun prepare(directory: File, candidate: OpenedBackup, options: BackupOptions) {
        if (!options.websiteData && !options.cookies) return
        val incoming = WebsiteDataFormat.index(File(candidate.directory, "website-data"))
        snapshot(File(directory, "old-website"), options, strings(incoming.getJSONArray("origins")))
        // Cookie paths do not imply that a resource origin has a website database.
        if (options.cookies) {
            val oldFile = File(directory, "old-website/index.json")
            val old = JSONObject(oldFile.readText())
            val allUrls = (strings(old.getJSONArray("urls")) + strings(incoming.getJSONArray("urls"))).toSet()
            old.put("urls", JSONArray(allUrls.toList())).put("cookies", cookies(allUrls))
            BackupTransaction.atomicWrite(oldFile, old.toString())
        }
        WebsiteDataFormat.validate(File(directory, "old-website"), options)
    }

    override fun install(candidate: OpenedBackup, options: BackupOptions) {
        if (options.websiteData || options.cookies) restore(File(candidate.directory, "website-data"), options)
    }

    override fun rollback(directory: File) {
        val source = File(directory, "old-website")
        if (!source.exists()) return
        val index = WebsiteDataFormat.index(source)
        restore(source, BackupOptions(false, false, index.getBoolean("websiteData"), index.getBoolean("cookieData")))
    }

    private fun restore(directory: File, options: BackupOptions) {
        val index = WebsiteDataFormat.index(directory)
        WebsiteDataFormat.validate(directory, BackupOptions(false, false, index.getBoolean("websiteData"), index.getBoolean("cookieData")))
        val savedOrigins = strings(index.getJSONArray("origins")).toSet()
        val known = WebsiteOrigins.urls(app) + strings(index.getJSONArray("urls")) + savedOrigins.map { "$it/" }
        if (options.websiteData) {
            for (origin in origins(savedOrigins).sorted()) {
                operate(origin, if (origin in savedOrigins) "import" else "clear", File(directory, WebsiteDataFormat.fileName(origin)))
            }
        }
        if (options.cookies) {
            val manager = CookieManager.getInstance()
            val current = cookies(known)
            // Delete by full cookie identity, preserving unrelated/unobserved cookie scopes.
            for (i in 0 until current.length()) {
                val row = current.getJSONObject(i)
                val value = row.getString("value")
                val parts = value.split(';')
                val attributes = parts.drop(1).filter { it.trim().substringBefore('=').lowercase() in setOf("domain", "path", "secure", "httponly", "samesite") }
                setCookie(manager, row.getString("url"), parts.first().substringBefore('=') + "=; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT; " + attributes.joinToString("; "), false)
            }
            val saved = index.getJSONArray("cookies")
            for (i in 0 until saved.length()) {
                val row = saved.getJSONObject(i)
                setCookie(manager, row.getString("url"), row.getString("value"), true)
            }
            manager.flush()
        }
        known.forEach { WebsiteOrigins.record(app, it) }
        savedOrigins.forEach { WebsiteOrigins.record(app, it, true) }
    }

    private fun setCookie(manager: CookieManager, url: String, value: String, requireAccepted: Boolean) {
        val done = CountDownLatch(1)
        var accepted = false
        ui { manager.setCookie(url, value) { accepted = it; done.countDown() } }
        await(done)
        check(!requireAccepted || accepted) { "网站 Cookie 恢复失败" }
    }

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    private fun operate(origin: String, action: String, file: File) {
        val done = CountDownLatch(1)
        var failure: String? = null
        val output = if (action == "export") FileOutputStream(file) else null
        val input = if (action == "import") file.bufferedReader(Charsets.UTF_8) else null
        val lock = Any()
        var active = true
        var size = 0L
        val bridge = object {
            @JavascriptInterface fun action() = action
            @JavascriptInterface fun origin() = origin
            @JavascriptInterface fun read(): String = synchronized(lock) {
                if (!active) return@synchronized ""
                val chars = CharArray(32768)
                val count = input?.read(chars) ?: -1
                if (count < 0) "" else String(chars, 0, count)
            }
            @JavascriptInterface fun write(text: String): Boolean = synchronized(lock) {
                if (!active || text.length > 32768 || output == null) return@synchronized false
                val bytes = text.toByteArray(Charsets.UTF_8)
                size += bytes.size
                if (size > WebsiteDataFormat.MAX_ORIGIN_BYTES) return@synchronized false
                try { output.write(bytes); true } catch (_: Exception) { false }
            }
            @JavascriptInterface fun finish(error: String) = synchronized(lock) {
                if (active) { failure = error.take(400).takeIf { it.isNotEmpty() }; done.countDown() }
            }
        }
        var view: WebView? = null
        try {
            val script = app.assets.open("website-data.js").bufferedReader().use { it.readText() }
            val name = "WebsiteData" + UUID.randomUUID().toString().replace("-", "")
            val offlineUrl = "$origin/"
            val html = "<!doctype html><html><head><meta charset=\"utf-8\"><link rel=\"icon\" href=\"data:,\"></head><body></body></html>"
            view = ui {
                WebView(app).apply {
                    CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    webChromeClient = object : android.webkit.WebChromeClient() {
                        override fun onConsoleMessage(message: android.webkit.ConsoleMessage): Boolean {
                            if (message.messageLevel() == android.webkit.ConsoleMessage.MessageLevel.ERROR) {
                                synchronized(lock) { failure = "网站备份脚本执行失败：" + message.message().take(300); done.countDown() }
                            }
                            return true
                        }
                    }
                    webViewClient = object : WebViewClient() {
                        private var started = false
                        override fun onPageFinished(view: WebView, url: String?) {
                            if (url != offlineUrl) {
                                synchronized(lock) { failure = "离线网站数据页来源不匹配"; done.countDown() }
                                return
                            }
                            if (started) return
                            started = true
                            view.evaluateJavascript(script.replace("__WEBSITE_BRIDGE__", name)) { }
                        }
                        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: android.webkit.WebResourceError) {
                            if (request.isForMainFrame) synchronized(lock) { failure = "无法打开离线网站数据页：${error.errorCode}"; done.countDown() }
                        }
                        override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                            synchronized(lock) { failure = "网站数据进程已退出，请重试"; done.countDown() }
                            return true
                        }
                    }
                    addJavascriptInterface(bridge, name)
                    // A synthetic document bypasses installed site Service Workers. No site HTML
                    // or stored value is interpolated into executable code.
                    loadDataWithBaseURL(offlineUrl, html, "text/html", "UTF-8", null)
                }
            }
            await(done)
            check(failure == null) { failure ?: "网站数据操作失败" }
            output?.fd?.sync()
        } finally {
            synchronized(lock) { active = false; input?.close(); output?.close() }
            ui {
                view?.let { retiring -> retiring.stopLoading(); retiring.destroy() }
            }
        }
    }

    private fun strings(array: JSONArray) = (0 until array.length()).map { array.getString(it) }

    private fun cookieIdentity(url: String, value: String): String {
        val parts = value.split(';')
        val attrs = parts.drop(1).associate { it.trim().substringBefore('=').lowercase() to it.trim().substringAfter('=', "") }
        return (attrs["domain"] ?: WebsiteDataFormat.origin(url)) + "\n" + (attrs["path"] ?: "/") + "\n" + parts.first().substringBefore('=')
    }
}
