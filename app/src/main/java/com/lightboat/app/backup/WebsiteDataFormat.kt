package com.lightboat.app.backup

import org.json.JSONObject
import java.io.File
import java.net.URI
import java.security.MessageDigest

/** A portable export, never a copy of Chromium's device/version-specific databases. */
internal object WebsiteDataFormat {
    const val MAX_ORIGINS = 512
    const val MAX_ORIGIN_BYTES = 32L * 1024 * 1024
    const val MAX_TOTAL_BYTES = 256L * 1024 * 1024
    const val MAX_INDEX_BYTES = 8L * 1024 * 1024
    val path = Regex("website-data/[a-f0-9]{64}\\.jsonl")

    fun origin(url: String): String? = runCatching {
        val uri = URI(url)
        val scheme = uri.scheme?.lowercase() ?: return null
        val host = uri.host?.lowercase() ?: return null
        if (scheme !in setOf("http", "https") || uri.rawUserInfo != null || uri.port !in -1..65535) return null
        val port = uri.port.takeUnless { it == -1 || it == (if (scheme == "https") 443 else 80) }
        "$scheme://$host" + (port?.let { ":$it" } ?: "")
    }.getOrNull()

    /** Cookie queries retain paths, but never query strings, fragments or credentials. */
    fun cookieUrl(url: String): String? = origin(url)?.let { base ->
        runCatching { base + URI(url).rawPath.orEmpty().ifEmpty { "/" } }.getOrNull()
    }
    fun fileName(origin: String) = MessageDigest.getInstance("SHA-256").digest(origin.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 255) } + ".jsonl"

    fun index(directory: File): JSONObject = JSONObject(BackupArchive.readText(File(directory, "index.json"), MAX_INDEX_BYTES))

    fun validate(directory: File, options: BackupOptions) {
        val index = index(directory)
        require(index.getInt("version") == 1) { "不支持此网站数据版本" }
        require(index.getBoolean("websiteData") == options.websiteData && index.getBoolean("cookieData") == options.cookies) { "网站数据与备份选项不一致" }
        val origins = index.getJSONArray("origins")
        require(origins.length() <= MAX_ORIGINS && (options.websiteData || origins.length() == 0)) { "网站数据数量或组件无效" }
        val seen = mutableSetOf<String>()
        var total = 0L
        for (i in 0 until origins.length()) {
            val name = origins.getString(i)
            require(origin(name) == name && seen.add(name)) { "网站来源无效或重复" }
            val file = File(directory, fileName(name))
            require(file.isFile && file.length() <= MAX_ORIGIN_BYTES) { "网站数据缺失或超过 32 MiB" }
            total += file.length()
            require(total <= MAX_TOTAL_BYTES) { "网站数据合计超过 256 MiB" }
            var header = false
            var ended = false
            val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            java.io.InputStreamReader(file.inputStream(), decoder).buffered().useLines { lines -> lines.forEach { line ->
                require(line.length <= 16 * 1024 * 1024 && !ended) { "网站数据记录过大或顺序无效" }
                val record = JSONObject(line)
                when (record.getString("type")) {
                    "header" -> { require(!header && record.getString("origin") == name && record.getInt("version") == 1); header = true }
                    "local" -> { require(header); record.getString("key"); record.getString("value") }
                    "database" -> { require(header); require(record.getString("name").length <= 4096 && record.getLong("version") > 0); record.getJSONArray("stores") }
                    "record" -> { require(header); record.getString("database"); record.getString("store"); record.getJSONObject("key"); record.getJSONObject("value") }
                    "end" -> { require(header); ended = true }
                    else -> error("不支持的网站数据记录")
                }
            } }
            require(header && ended) { "网站数据不完整" }
        }
        val cookies = index.getJSONArray("cookies")
        require(cookies.length() <= 20000 && (options.cookies || cookies.length() == 0)) { "Cookie 数量或组件无效" }
        for (i in 0 until cookies.length()) {
            val cookie = cookies.getJSONObject(i)
            require(cookieUrl(cookie.getString("url")) == cookie.getString("url")) { "Cookie 来源无效" }
            val value = cookie.getString("value")
            require(value.length in 1..16384 && value.none { it == '\r' || it == '\n' || it == '\u0000' }) { "Cookie 数据无效" }
        }
        val urls = index.getJSONArray("urls")
        require(urls.length() <= 20000)
        for (i in 0 until urls.length()) require(cookieUrl(urls.getString(i)) == urls.getString(i))
        val expected = seen.map(::fileName).toSet() + "index.json"
        require(directory.listFiles().orEmpty().all { it.isFile && it.name in expected }) { "网站数据包含未知文件" }
    }
}
