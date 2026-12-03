package com.lightboat.app.backup

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.ScriptHandler

/** Only origin/path metadata; no page contents, query tokens or browsing log. */
internal object WebsiteOrigins {
    private const val PREFS = "website-origins"
    private const val BRIDGE = "LightboatWebsiteOrigin"
    private var cachedUrls: LinkedHashSet<String>? = null
    private var cachedOrigins: LinkedHashSet<String>? = null
    private var scheduled = false
    private val handler = Handler(Looper.getMainLooper())
    @Synchronized private fun load(context: Context) {
        if (cachedUrls != null) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        cachedUrls = LinkedHashSet(prefs.getStringSet("urls", emptySet()).orEmpty())
        cachedOrigins = LinkedHashSet(prefs.getStringSet("origins", emptySet()).orEmpty())
    }
    @Synchronized fun record(context: Context, url: String, document: Boolean = false) {
        val clean = WebsiteDataFormat.cookieUrl(url) ?: return
        load(context)
        val urls = cachedUrls!!
        val origins = cachedOrigins!!
        var changed = false
        if (document) changed = origins.add(WebsiteDataFormat.origin(clean)!!)
        if (urls.size < 20000) changed = urls.add(clean) || changed
        if (!changed || scheduled) return
        scheduled = true
        val app = context.applicationContext
        handler.postDelayed({ synchronized(this) {
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putStringSet("urls", cachedUrls!!.toSet()).putStringSet("origins", cachedOrigins!!.toSet()).apply()
            scheduled = false
        } }, 1000)
    }
    @Synchronized fun urls(context: Context): Set<String> { load(context); return cachedUrls!!.toSet() }
    @Synchronized fun origins(context: Context): Set<String> { load(context); return cachedOrigins!!.toSet() }

    fun install(context: Context, view: WebView, current: () -> Boolean): ScriptHandler {
        WebViewCompat.addWebMessageListener(view, BRIDGE, setOf("*")) { _, message, origin, _, _ ->
            if (current() && message.type == WebMessageCompat.TYPE_STRING) record(context, origin.toString(), true)
        }
        return WebViewCompat.addDocumentStartJavaScript(view,
            "try { $BRIDGE.postMessage('origin'); } catch (_) {}", setOf("*"))
    }
    fun uninstall(view: WebView) = WebViewCompat.removeWebMessageListener(view, BRIDGE)
}
