package com.mmp.kutumb

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.MediaStore
import android.provider.Settings
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.StatFs
import android.telephony.TelephonyManager
import android.util.Base64
import java.net.NetworkInterface
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.MimeTypeMap
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.FileProvider
import androidx.core.graphics.ColorUtils
import androidx.core.location.LocationManagerCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * ॲप-पानासाठी window.MDBridge. सर्व क्षमता सामान्य स्वरूपात आहेत, जेणेकरून
 * नवीन वैशिष्ट्ये फक्त ॲप-पान बदलून (ऑफिसमधून अपडेट प्रकाशित करून) जोडता येतील.
 * दीर्घ काम करणाऱ्या पद्धती निकाल callback नावाच्या JS फंक्शनला देतात.
 */
class Bridge(private val a: MainActivity) {

    private val ctx: Context get() = a.applicationContext

    // ---------------------------------------------------------------- ओळख व पत्ता
    @JavascriptInterface
    fun getConfig(): String = JSONObject().apply {
        put("server", Shell.server(ctx))
        put("servers", JSONArray(Shell.servers(ctx)))
        put("uuid", Shell.uuid(ctx))
        put("model", "${Build.MANUFACTURER} ${Build.MODEL}")
        put("android", Build.VERSION.SDK_INT)
        put("shellVersion", Shell.SHELL_VERSION)
        put("bundleVersion", Shell.bundleVersion(ctx))
        put("readyVersion", Shell.prefs(ctx).getInt("ready_version", 0))
        put("capabilities", JSONArray(listOf("scanQR", "openLink", "share", "saveFile", "store", "backup", "notify", "peer", "deviceInfo",
            "permissions", "http", "backgroundJob", "statusBar", "orientation", "keepScreenOn", "vibrate", "clipboard",
            "settings", "update")))
    }.toString()

    /** नवीन पत्ता तपासून जतन; यशस्वी झाल्यास ॲप-पान उतरवणे. cb({ok, error}) */
    @JavascriptInterface
    fun setServer(url: String, cb: String) {
        var u = url.trim()
        if (u.startsWith("{")) {
            try {
                val o = JSONObject(u)
                u = o.optString("url", o.optString("server", ""))
            } catch (_: Exception) { }
        }
        u = u.trim().trimEnd('/')
        if (!u.startsWith("http")) u = "http://$u"
        val target = u
        a.io.execute {
            try {
                val r = Shell.request(ctx, "GET", "$target/api/ping", timeoutMs = 8000)
                val ok = r.code == 200 && JSONObject(r.body).optBoolean("ok")
                if (!ok) throw IllegalStateException()
                Shell.setServer(ctx, target)
                a.callJs(cb, JSONObject().put("ok", true).put("server", target).toString())
                a.runOnUiThread { a.checkBundle(true, false) }
            } catch (e: Exception) {
                a.callJs(cb, JSONObject().put("ok", false)
                    .put("error", "या पत्त्यावर प्रणाली सापडली नाही. फोन प्रणालीच्या WiFi वर आहे का ते तपासा.").toString())
            }
        }
    }

    /** QR शिवाय प्रणाली शोधणे (WiFi / हॉटस्पॉट नेटवर्क व जवळचे ॲप-फोन). सापडल्यास पत्ता जतन. cb({ok, servers}) */
    @JavascriptInterface
    fun discoverServer(cb: String) {
        a.io.execute {
            val list = try { Discovery.find(ctx) } catch (e: Exception) { emptyList() }
            if (list.isNotEmpty()) {
                Shell.addServers(ctx, list)
                if (Shell.server(ctx).isEmpty() || !Discovery.verify(Shell.server(ctx))) Shell.prefs(ctx).edit().putString("server", list[0]).apply()
            }
            a.callJs(cb, Discovery.toJson(list))
        }
    }

    /** पर्यायी पत्ते (उदा. Tailscale व संस्थेचे WiFi) */
    @JavascriptInterface
    fun setServers(json: String) {
        try {
            val arr = JSONArray(json)
            Shell.addServers(ctx, (0 until arr.length()).map { arr.optString(it) })
        } catch (_: Exception) { }
    }

    @JavascriptInterface
    fun useServer(url: String) {
        val u = url.trim().trimEnd('/')
        if (u.startsWith("http")) Shell.prefs(ctx).edit().putString("server", u).apply()
    }

    @JavascriptInterface
    fun scanQR(cb: String) = a.scan(cb, "प्रणालीचा QR स्कॅन करा")

    @JavascriptInterface
    fun scanQRWithPrompt(cb: String, prompt: String) = a.scan(cb, prompt)

    /** जुन्या ॲप-पानासाठी: QR स्कॅन करून पत्ता बदलणे */
    @JavascriptInterface
    fun rescan() = a.scan("__mdRescan", "प्रणालीचा QR स्कॅन करा")

    // ---------------------------------------------------------------- अपडेट
    @JavascriptInterface
    fun checkUpdate() = a.runOnUiThread { a.checkBundle(false, true) }

    @JavascriptInterface
    fun checkUpdateSilent() = a.runOnUiThread { a.checkBundle(false, false) }

    @JavascriptInterface
    fun applyUpdate(): Boolean = a.applyReadyUpdate()

    @JavascriptInterface
    fun bundleOk() = a.runOnUiThread { a.bundleOk() }

    @JavascriptInterface
    fun reload() = a.runOnUiThread { a.loadApp() }

    // ---------------------------------------------------------------- बाहेरची ॲप्स व शेअर
    /** http(s), tel:, sms:, mailto:, geo:, whatsapp:, intent: — सर्व */
    @JavascriptInterface
    fun openLink(url: String) = a.openExternal(url)

    @JavascriptInterface
    fun callNow(number: String) {
        val n = number.filter { it.isDigit() || it == '+' }
        if (a.hasPerm("phone")) a.runOnUiThread {
            try { a.startActivity(Intent(Intent.ACTION_CALL, Uri.parse("tel:$n")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            catch (e: Exception) { a.openExternal("tel:$n") }
        } else a.openExternal("tel:$n")
    }

    @JavascriptInterface
    fun shareText(text: String) = a.runOnUiThread {
        a.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), "पाठवा"))
    }

    /** WhatsApp वर ठरावीक क्रमांकाला संदेश (क्रमांक 10 अंकी असल्यास 91 जोडले जाते) */
    @JavascriptInterface
    fun whatsapp(number: String, text: String) {
        var n = number.filter { it.isDigit() }
        if (n.length == 10) n = "91$n"
        a.openExternal("https://wa.me/$n?text=" + Uri.encode(text))
    }

    @JavascriptInterface
    fun shareFile(url: String, name: String) {
        a.io.execute {
            try {
                val f = File(File(a.cacheDir, "share").apply { mkdirs() }, safeName(name))
                Shell.download(ctx, url, f)
                shareUri(provider(f), name)
            } catch (e: Exception) { a.toast("फाईल मिळाली नाही") }
        }
    }

    @JavascriptInterface
    fun shareFileData(dataUrl: String, name: String) {
        a.io.execute {
            try { shareUri(provider(writeData(dataUrl, name)), name) } catch (e: Exception) { a.toast("फाईल तयार झाली नाही") }
        }
    }

    /** फोनच्या Download / कुटुंब सर्वेक्षण फोल्डरमध्ये फाईल जतन. cb({ok, path}) */
    @JavascriptInterface
    fun saveFile(dataUrl: String, name: String, cb: String) {
        a.io.execute {
            val res = JSONObject()
            try {
                val bytes = decode(dataUrl)
                res.put("ok", true).put("path", writePublic(safeName(name), bytes, "", false))
            } catch (e: Exception) { res.put("ok", false).put("error", e.message ?: "") }
            a.callJs(cb, res.toString())
        }
    }

    // ---------------------------------------------------------------- साठवण
    @JavascriptInterface
    fun storeGet(key: String): String? = Shell.storeGet(ctx, key)

    @JavascriptInterface
    fun storeSet(key: String, value: String) = Shell.storeSet(ctx, key, value)

    @JavascriptInterface
    fun storeDel(key: String) = Shell.storeDel(ctx, key)

    /**
     * ॲप काढले (uninstall) तरी टिकणारी प्रत: Download/कुटुंब सर्वेक्षण/सुरक्षित प्रत/ मध्ये.
     * रिकामा मजकूर दिल्यास ती प्रत काढली जाते.
     */
    @JavascriptInterface
    fun backupWrite(name: String, text: String): Boolean = try {
        if (text.isEmpty()) deletePublic(safeName(name), "सुरक्षित प्रत")
        else writePublic(safeName(name), text.toByteArray(Charsets.UTF_8), "सुरक्षित प्रत", true)
        true
    } catch (e: Exception) { false }

    // ---------------------------------------------------------------- फोनची माहिती (ॲडमिनसाठी)
    /** IMEI Android 10 पासून ॲप्सना मिळत नाही; त्याऐवजी Android ID (हा फोन + हे ॲप यासाठी स्थिर, ॲप पुन्हा बसवले तरी तोच) */
    @JavascriptInterface
    fun deviceInfo(): String {
        val o = JSONObject()
        try { o.put("androidId", Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ANDROID_ID) ?: "") } catch (_: Exception) { }
        o.put("manufacturer", Build.MANUFACTURER).put("model", Build.MODEL)
        o.put("android", Build.VERSION.RELEASE + " (SDK " + Build.VERSION.SDK_INT + ")")
        try {
            val list = NetworkInterface.getNetworkInterfaces().toList().flatMap { ni ->
                ni.inetAddresses.toList().filter { !it.isLoopbackAddress && it.hostAddress?.contains(':') == false }.map { Pair(ni.name, it.hostAddress ?: "") }
            }
            o.put("ips", list.joinToString(",") { it.second })
            o.put("ipsDetail", list.joinToString(", ") { it.first + " " + it.second })
        } catch (_: Exception) { }
        try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val caps = cm.getNetworkCapabilities(cm.activeNetwork)
            o.put("network", when {
                caps == null -> "नेटवर्क नाही"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN (Tailscale)"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WiFi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "मोबाईल डेटा"
                else -> "इतर"
            })
        } catch (_: Exception) { }
        try { o.put("sim", (ctx.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager).simOperatorName ?: "") } catch (_: Exception) { }
        try {
            val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            o.put("battery", bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).toString() + "%" + (if (bm.isCharging) " · चार्जिंग" else ""))
        } catch (_: Exception) { }
        try { o.put("storageFree", "%.1f GB".format(StatFs(ctx.filesDir.path).availableBytes / 1e9)) } catch (_: Exception) { }
        o.put("shell", Shell.SHELL_VERSION.toString())
        return o.toString()
    }

    // ---------------------------------------------------------------- फोन-ते-फोन
    @JavascriptInterface
    fun peerConfig(json: String) {
        Shell.prefs(ctx).edit().putString("peer_cfg", json).apply()
        a.runOnUiThread { PeerService.onConfig(a) }
    }

    /** स्वतःची बंद (कूटबद्ध) नोंद साठ्यात */
    @JavascriptInterface
    fun peerAdd(json: String): Boolean = try { Peer.add(ctx, JSONObject(json), true) } catch (e: Exception) { false }

    @JavascriptInterface
    fun peerStatus(): String = Peer.status(ctx).toString()

    // ---------------------------------------------------------------- पार्श्वभूमीतील सिंक
    @JavascriptInterface
    fun setBackgroundJob(json: String) = SyncWorker.schedule(ctx, json)

    @JavascriptInterface
    fun clearBackgroundJob() = SyncWorker.cancel(ctx)

    /** HTTP विनंती कवचातून. req = {method, path|url, body, headers, timeout}; cb({ok, status, body, error}) */
    @JavascriptInterface
    fun http(reqJson: String, cb: String) {
        a.io.execute {
            val out = JSONObject()
            try {
                val q = JSONObject(reqJson)
                val h = HashMap<String, String>()
                q.optJSONObject("headers")?.let { o -> o.keys().forEach { k -> h[k] = o.optString(k) } }
                val target = q.optString("url").ifEmpty { q.optString("path") }
                val r = Shell.request(ctx, q.optString("method", "GET"), target,
                    if (q.has("body")) q.optString("body") else null, h, q.optInt("timeout", 30000))
                out.put("ok", r.code in 200..299).put("status", r.code).put("body", r.body).put("server", r.base)
            } catch (e: Exception) { out.put("ok", false).put("status", 0).put("error", e.message ?: "network") }
            a.callJs(cb, out.toString())
        }
    }

    // ---------------------------------------------------------------- परवानग्या व सेटिंग्ज
    @JavascriptInterface
    fun hasPermission(name: String): Boolean = a.hasPerm(name)

    @JavascriptInterface
    fun requestPermission(name: String, cb: String) = a.requestPermissionJs(name, cb)

    @JavascriptInterface
    fun isLocationEnabled(): Boolean =
        LocationManagerCompat.isLocationEnabled(ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager)

    @JavascriptInterface
    fun openSettings(which: String) = a.runOnUiThread {
        val i = when (which) {
            "location" -> Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
            "wifi" -> Intent(Settings.ACTION_WIFI_SETTINGS)
            "battery" -> Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + a.packageName))
            "alarms" -> if (Build.VERSION.SDK_INT >= 31) Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:" + a.packageName))
                        else Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + a.packageName))
            "notifications" -> if (Build.VERSION.SDK_INT >= 26)
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, a.packageName)
            else Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + a.packageName))
            else -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + a.packageName))
        }
        try { a.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) { }
    }

    // ---------------------------------------------------------------- सूचना
    @JavascriptInterface
    fun notify(id: Int, title: String, text: String) {
        if (!a.hasPerm("notifications")) return
        val nm = NotificationManagerCompat.from(ctx)
        if (Build.VERSION.SDK_INT >= 26) {
            (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(NotificationChannel("mmpks", "सूचना", NotificationManager.IMPORTANCE_DEFAULT))
        }
        val pi = PendingIntent.getActivity(ctx, 0, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = NotificationCompat.Builder(ctx, "mmpks")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setColor(Color.parseColor("#8E1B16"))
            .setContentTitle(title).setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(pi).setAutoCancel(true).build()
        try { nm.notify(id, n) } catch (_: SecurityException) { }
    }

    // ---------------------------------------------------------------- दिसणे
    @JavascriptInterface
    fun setStatusBarColor(hex: String) = a.runOnUiThread {
        try {
            val c = Color.parseColor(hex)
            a.window.statusBarColor = c
            WindowInsetsControllerCompat(a.window, a.window.decorView).isAppearanceLightStatusBars = ColorUtils.calculateLuminance(c) > 0.5
        } catch (_: Exception) { }
    }

    @JavascriptInterface
    fun setOrientation(mode: String) = a.runOnUiThread {
        a.requestedOrientation = when (mode) {
            "portrait" -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            "landscape" -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    @JavascriptInterface
    fun keepScreenOn(on: Boolean) = a.runOnUiThread {
        if (on) a.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else a.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    @JavascriptInterface
    fun setTextZoom(percent: Int) = a.runOnUiThread { a.web.settings.textZoom = percent.coerceIn(50, 200) }

    @JavascriptInterface
    fun vibrate(ms: Int) {
        val v = ctx.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator ?: return
        if (Build.VERSION.SDK_INT >= 26) {
            v.vibrate(VibrationEffect.createOneShot(ms.toLong().coerceIn(10, 2000), VibrationEffect.DEFAULT_AMPLITUDE))
        } else {
            @Suppress("DEPRECATION")
            v.vibrate(ms.toLong())
        }
    }

    @JavascriptInterface
    fun toast(text: String) = a.toast(text)

    @JavascriptInterface
    fun copyText(text: String) = a.runOnUiThread {
        (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("text", text))
    }

    @JavascriptInterface
    fun exitApp() = a.runOnUiThread { a.moveTaskToBack(true) }

    // ---------------------------------------------------------------- फाईल मदतनीस
    private fun safeName(name: String): String {
        val bad = charArrayOf('/', '\\', ':', '*', '?', '"', '<', '>', '|')
        val c = name.map { if (it.code < 32 || bad.contains(it)) ' ' else it }.joinToString("").replace(Regex("\\s+"), " ").trim().trimStart('.')
        return if (c.isEmpty()) "file" else c.take(120)
    }

    private fun decode(dataUrl: String): ByteArray {
        val i = dataUrl.indexOf(',')
        val head = if (i >= 0) dataUrl.substring(0, i) else ""
        val body = if (i >= 0) dataUrl.substring(i + 1) else dataUrl
        return if (head.contains(";base64") || i < 0) Base64.decode(body, Base64.DEFAULT) else Uri.decode(body).toByteArray(Charsets.UTF_8)
    }

    private fun writeData(dataUrl: String, name: String): File {
        val f = File(File(a.cacheDir, "share").apply { mkdirs() }, safeName(name))
        f.writeBytes(decode(dataUrl))
        return f
    }

    private fun provider(f: File): Uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".fileprovider", f)

    private fun mime(name: String) =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"

    private fun shareUri(uri: Uri, name: String) = a.runOnUiThread {
        val i = Intent(Intent.ACTION_SEND).setType(mime(name)).putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        a.startActivity(Intent.createChooser(i, "पाठवा"))
    }

    private val appFolder = "कुटुंब सर्वेक्षण"

    /** सार्वजनिक Download/कुटुंब सर्वेक्षण[/sub] मध्ये लिहिणे; replace=true असल्यास याच ॲपची जुनी प्रत बदलणे. */
    private fun writePublic(name: String, bytes: ByteArray, sub: String, replace: Boolean): String {
        val rel = Environment.DIRECTORY_DOWNLOADS + "/" + appFolder + (if (sub.isNotEmpty()) "/$sub" else "") + "/"
        if (Build.VERSION.SDK_INT >= 29) {
            val res = ctx.contentResolver
            val coll = MediaStore.Downloads.EXTERNAL_CONTENT_URI
            var uri: Uri? = null
            if (replace) {
                res.query(coll, arrayOf(MediaStore.MediaColumns._ID),
                    "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH}=?", arrayOf(name, rel), null)?.use { c ->
                    if (c.moveToFirst()) uri = Uri.withAppendedPath(coll, c.getLong(0).toString())
                }
            }
            if (uri == null) {
                val v = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime(name))
                    put(MediaStore.MediaColumns.RELATIVE_PATH, rel)
                }
                uri = res.insert(coll, v) ?: throw IllegalStateException("insert failed")
            }
            res.openOutputStream(uri!!, "wt")!!.use { it.write(bytes) }
            return rel + name
        }
        val base = if (a.hasPerm("storage")) Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                   else (ctx.getExternalFilesDir(null) ?: ctx.filesDir)
        val dir = File(base, appFolder + (if (sub.isNotEmpty()) "/$sub" else "")).apply { mkdirs() }
        val f = File(dir, name)
        f.writeBytes(bytes)
        return f.absolutePath
    }

    private fun deletePublic(name: String, sub: String) {
        val rel = Environment.DIRECTORY_DOWNLOADS + "/" + appFolder + "/" + sub + "/"
        if (Build.VERSION.SDK_INT >= 29) {
            ctx.contentResolver.delete(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH}=?", arrayOf(name, rel))
        } else {
            val base = if (a.hasPerm("storage")) Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                       else (ctx.getExternalFilesDir(null) ?: ctx.filesDir)
            File(base, "$appFolder/$sub/$name").delete()
        }
    }
}
