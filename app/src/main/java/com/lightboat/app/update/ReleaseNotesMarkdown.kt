package com.lightboat.app.update

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.Spanned
import android.widget.TextView
import com.lightboat.app.R
import io.noties.markwon.AbstractMarkwonPlugin
import io.noties.markwon.Markwon
import io.noties.markwon.MarkwonConfiguration
import io.noties.markwon.core.MarkwonTheme
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Native CommonMark text; no WebView, remote image loader or HTML plugin. */
internal class ReleaseNotesMarkdown(context: Context) {
    private val markwon = Markwon.builder(context)
        .usePlugin(object : AbstractMarkwonPlugin() {
            override fun configureTheme(builder: MarkwonTheme.Builder) {
                builder.linkColor(context.getColor(R.color.accent)).headingBreakHeight(0)
            }

            override fun configureConfiguration(builder: MarkwonConfiguration.Builder) {
                builder.linkResolver { view, link ->
                    // Release text is remote content. Only an explicit tap on a web link can leave the app.
                    val url = link.toHttpUrlOrNull()?.takeIf { it.username.isEmpty() && it.password.isEmpty() }
                        ?: return@linkResolver
                    try {
                        view.context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url.toString()))
                            .addCategory(Intent.CATEGORY_BROWSABLE))
                    } catch (_: ActivityNotFoundException) {
                        // Devices without a browser can still read and select the release notes.
                    } catch (_: SecurityException) {
                        // A restricted device may disallow external browsing.
                    }
                }
            }
        })
        .build()

    fun render(source: String): Spanned = markwon.toMarkdown(source)

    fun bind(view: TextView, text: Spanned) = markwon.setParsedMarkdown(view, text)
}
