package com.mmp.kutumb

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.UUID

/**
 * कवचाची स्थिर माहिती: ऑफिस सर्वरचे पत्ते, फोनची ओळख, ॲप-पानाची आवृत्ती,
 * आणि ॲप-पानासाठी कायमस्वरूपी साठवण (WebView च्या साठवणीव्यतिरिक्त दुसरी प्रत).
 */
object Shell {
    const val SHELL_VERSION = 1
    const val ASSET_HOST = "appassets.androidplatform.net"
    const val BUNDLE_MARK = "mmpks-bundle"
    private const val PREFS = "mmpks_shell"

    fun prefs(ctx: Context): SharedPreferences = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun server(ctx: Context): String = prefs(ctx).getString("server", "") ?: ""

    fun setServer(ctx: Context, url: String) {
        prefs(ctx).edit().putString("server", url.trim().trimEnd('/')).apply()
        addServers(ctx, listOf(url))
    }

    /** प्रयत्न करायचे सर्व पत्ते — सध्याचा पत्ता प्रथम. */
    fun servers(ctx: Context): List<String> {
        val out = ArrayList<String>()
        val cur = server(ctx)
        if (cur.isNotEmpty()) out.add(cur)
        try {
            val arr = JSONArray(prefs(ctx).getString("servers", "[]"))
            for (i in 0 until arr.length()) {
                val u = arr.optString(i).trim().trimEnd('/')
                if (u.startsWith("http") && !out.contains(u)) out.add(u)
            }
        } catch (_: Exception) { }
        return out
    }

    fun addServers(ctx: Context, list: List<String>) {
        val all = LinkedHashSet<String>()
        try {
            val arr = JSONArray(prefs(ctx).getString("servers", "[]"))
            for (i in 0 until arr.length()) all.add(arr.optString(i))
        } catch (_: Exception) { }
        list.map { it.trim().trimEnd('/') }.filter { it.startsWith("http") }.forEach { all.add(it) }
        prefs(ctx).edit().putString("servers", JSONArray(all.toList().takeLast(6)).toString()).apply()
    }

    fun uuid(ctx: Context): String {
        val p = prefs(ctx)
        var u = p.getString("uuid", null)
        if (u == null) {
            u = UUID.randomUUID().toString() + UUID.randomUUID().toString().take(8)
            p.edit().putString("uuid", u).apply()
        }
        return u
    }

    fun bundleVersion(ctx: Context) = prefs(ctx).getInt("bundle_version", 0)

    fun bundlesDir(ctx: Context) = File(ctx.filesDir, "bundles").apply { mkdirs() }

    fun bundleFile(ctx: Context, v: Int) = File(bundlesDir(ctx), "v$v.html")

    // ---------------------------------------------------------------- HTTP
    class HttpResult(val code: Int, val body: String, val base: String)

    /** पत्ता क्रमाने प्रयत्न; यशस्वी पत्ता "सध्याचा" होतो. path "/api/..." किंवा पूर्ण URL. */
    fun request(ctx: Context, method: String, path: String, body: String? = null,
                headers: Map<String, String> = emptyMap(), timeoutMs: Int = 20000): HttpResult {
        val targets = if (path.startsWith("http")) listOf("") else servers(ctx)
        if (targets.isEmpty()) throw IllegalStateException("no server")
        var last: Exception? = null
        for (base in targets) {
            try {
                val c = URL(base + path).openConnection() as HttpURLConnection
                c.requestMethod = method
                c.connectTimeout = 6000
                c.readTimeout = timeoutMs
                headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
                if (body != null) {
                    c.doOutput = true
                    if (!headers.containsKey("Content-Type")) c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                }
                val code = c.responseCode
                val stream = if (code >= 400) c.errorStream else c.inputStream
                val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                if (base.isNotEmpty() && base != server(ctx)) prefs(ctx).edit().putString("server", base).apply()
                return HttpResult(code, text, base)
            } catch (e: Exception) {
                last = e
            }
        }
        throw last ?: IllegalStateException("unreachable")
    }

    /** फाईल जशीच्या तशी उतरवणे (PDF, चित्र इ.) */
    fun download(ctx: Context, path: String, out: File) {
        val targets = if (path.startsWith("http")) listOf("") else servers(ctx)
        var last: Exception? = null
        for (base in targets) {
            try {
                val c = URL(base + path).openConnection() as HttpURLConnection
                c.connectTimeout = 6000
                c.readTimeout = 120000
                if (c.responseCode !in 200..299) throw IllegalStateException("HTTP " + c.responseCode)
                c.inputStream.use { input -> out.outputStream().use { input.copyTo(it) } }
                return
            } catch (e: Exception) { last = e }
        }
        throw last ?: IllegalStateException("unreachable")
    }

    // ---------------------------------------------------------------- साठवण
    private fun storeDir(ctx: Context) = File(ctx.filesDir, "store").apply { mkdirs() }

    private fun keyFile(ctx: Context, key: String): File {
        val h = MessageDigest.getInstance("SHA-1").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(storeDir(ctx), "$h.txt")
    }

    fun storeGet(ctx: Context, key: String): String? {
        val f = keyFile(ctx, key)
        return if (f.exists()) f.readText(Charsets.UTF_8) else null
    }

    fun storeSet(ctx: Context, key: String, value: String) {
        val f = keyFile(ctx, key)
        val tmp = File(f.path + ".tmp")
        tmp.writeText(value, Charsets.UTF_8)
        if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
    }

    fun storeDel(ctx: Context, key: String) { keyFile(ctx, key).delete() }
}
