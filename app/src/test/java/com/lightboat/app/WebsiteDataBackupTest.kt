package com.lightboat.app

import com.lightboat.app.backup.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WebsiteDataBackupTest {
    @get:Rule val temporary = TemporaryFolder()
    private val origin = "https://example.com"
    private fun payload(options: BackupOptions): File = temporary.newFolder().apply {
        resolve("config.json").writeText(ConfigCodec.encode(AppConfig.EMPTY))
        val directory = resolve("website-data").apply { mkdirs() }
        val origins = if (options.websiteData) listOf(origin) else emptyList()
        directory.resolve("index.json").writeText(JSONObject().put("version", 1).put("origins", JSONArray(origins))
            .put("urls", JSONArray(listOf("$origin/account/")))
            .put("websiteData", options.websiteData).put("cookieData", options.cookies)
            .put("cookies", JSONArray().apply { if (options.cookies) put(JSONObject().put("url", "$origin/account/")
                .put("value", "session=test; Path=/account/; Secure; HttpOnly; SameSite=Lax")) }).toString())
        if (options.websiteData) directory.resolve(WebsiteDataFormat.fileName(origin)).writeText(
            JSONObject().put("type", "header").put("version", 1).put("origin", origin).toString() + "\n" +
                JSONObject().put("type", "local").put("key", "custom").put("value", "规则😀").toString() + "\n" +
                "{\"type\":\"end\"}\n")
    }

    @Test fun websiteAndCookieComponentsRoundTripIndependentlyInVersionThree() {
        for (options in listOf(BackupOptions(false, false, true, false), BackupOptions(false, false, false, true), BackupOptions(false, false, true, true))) {
            val source = payload(options)
            val zip = temporary.newFile()
            BackupArchive.write(source, zip, "old device", "unchanged", options) { fail("No GM stores") }
            val opened = BackupArchive.open(zip, File(temporary.newFolder(), "opened")) { fail("No GM stores") }
            assertEquals(options, opened.info.options)
            assertEquals(source.resolve("website-data/index.json").readText(), opened.directory.resolve("website-data/index.json").readText())
            assertEquals(3, java.util.zip.ZipFile(zip).use { JSONObject(it.getInputStream(it.getEntry("manifest.json")).reader().readText()).getInt("version") })
        }
    }

    @Test fun invalidOriginsTruncatedRecordsAndExtraFilesAreRejected() {
        val options = BackupOptions(false, false, true, false)
        val source = payload(options)
        val directory = source.resolve("website-data")
        val file = directory.resolve(WebsiteDataFormat.fileName(origin))
        val original = file.readText()
        file.writeText(original.substringBeforeLast("{\"type\":\"end\"}"))
        assertThrows(Exception::class.java) { WebsiteDataFormat.validate(directory, options) }
        file.writeText(original)
        directory.resolve("unknown.json").writeText("{}")
        assertThrows(Exception::class.java) { WebsiteDataFormat.validate(directory, options) }
        assertNull(WebsiteDataFormat.origin("file:///etc/data"))
        assertNull(WebsiteDataFormat.origin("https://user:password@example.com"))
        assertEquals("https://example.com", WebsiteDataFormat.origin("https://EXAMPLE.com:443/path?token=secret"))
        assertEquals("http://example.com:8080", WebsiteDataFormat.origin("http://example.com:8080/"))
        assertEquals("https://example.com/account/", WebsiteDataFormat.cookieUrl("https://example.com/account/?token=secret#fragment"))
    }

    @Test fun websiteFailureRollsBackFilesAndWebsiteStateAndPendingStartupUsesTheSameRollback() {
        val root = temporary.newFolder()
        val config = ConfigCodec.encode(AppConfig.EMPTY)
        root.resolve("config.json").writeText(config)
        var site = "old website"
        val website = object : WebsiteRestore {
            override fun prepare(directory: File, candidate: OpenedBackup, options: BackupOptions) {
                directory.resolve("old-website").mkdirs(); directory.resolve("old-website/state").writeText(site)
            }
            override fun install(candidate: OpenedBackup, options: BackupOptions) { site = "partial website"; error("simulated quota failure") }
            override fun rollback(directory: File) { site = directory.resolve("old-website/state").readText() }
        }
        val options = BackupOptions(false, false, true, false)
        val candidate = OpenedBackup(payload(options), AppConfig.EMPTY, BackupPreferences(null, false), BackupInfo("id", 1, "old", "test", 0, 0, 0, 0, options))
        val transaction = BackupTransaction(root, website) {}
        assertThrows(IllegalStateException::class.java) { transaction.install(candidate, config, BackupPreferences(null, false), options) }
        assertEquals("old website", site)
        assertEquals(config, root.resolve("config.json").readText())
        val pending = root.resolve("webdav-restore-transaction").apply { mkdirs() }
        pending.resolve("old-website").mkdirs(); pending.resolve("old-website/state").writeText("before crash")
        pending.resolve("old-config.json").writeText(config)
        pending.resolve("old-preferences.json").writeText("{\"categoryId\":null,\"favoritesOnly\":false}")
        pending.resolve("state.json").writeText("{\"state\":\"pending\"}")
        site = "interrupted"
        transaction.recover()
        assertEquals("before crash", site)
    }
}
