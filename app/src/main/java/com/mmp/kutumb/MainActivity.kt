package com.mmp.kutumb

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.webkit.WebViewAssetLoader
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/**
 * पातळ कवच: ऑफिसकडून आलेले ॲप-पान (bundle) फोनवर साठवून WebView मध्ये दाखवते.
 * पान, प्रश्न, नियम, रंग, मजकूर — सर्व काही ऑफिसच्या प्रणालीतून बदलते; हे कवच बदलावे लागत नाही.
 */
class MainActivity : AppCompatActivity() {

    lateinit var web: WebView
    val io = Executors.newFixedThreadPool(3)
    val main = Handler(Looper.getMainLooper())

    private var fileCb: ValueCallback<Array<Uri>>? = null
    private var cameraUri: Uri? = null
    private var pendingGeo: Pair<String, GeolocationPermissions.Callback>? = null
    private var pendingWebPerm: PermissionRequest? = null
    private var permJsCb: String? = null
    private var permPurpose = ""
    private var scanJsCb: String? = null
    private var trialCheck: Runnable? = null
    private var lastUpdateCheck = 0L
    private var dialogOpen = false

    // ---------------------------------------------------------------- निकाल घेणारे
    private val fileChooser = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val cb = fileCb ?: return@registerForActivityResult
        fileCb = null
        var uris: Array<Uri>? = null
        if (res.resultCode == RESULT_OK) {
            val data = res.data
            uris = WebChromeClient.FileChooserParams.parseResult(res.resultCode, data)
            if ((uris == null || uris.isEmpty()) && cameraUri != null) uris = arrayOf(cameraUri!!)
        }
        cameraUri = null
        cb.onReceiveValue(uris)
    }

    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { map ->
        val granted = map.values.all { it }
        when (permPurpose) {
            "geo" -> pendingGeo?.let { (o, cb) -> cb.invoke(o, granted || hasPerm("location"), false) }
            "web" -> pendingWebPerm?.let { req -> if (granted) req.grant(req.resources) else req.deny() }
            "js" -> permJsCb?.let { callJs(it, if (granted) "true" else "false") }
        }
        pendingGeo = null; pendingWebPerm = null; permJsCb = null; permPurpose = ""
    }

    private val scanLauncher = registerForActivityResult(ScanContract()) { r ->
        val cb = scanJsCb ?: return@registerForActivityResult
        scanJsCb = null
        callJs(cb, JSONObject.quote(r.contents ?: ""))
    }

    // ---------------------------------------------------------------- सुरुवात
    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        web.setBackgroundColor(Color.parseColor("#FBF7EF"))
        setContentView(web)

        val loader = WebViewAssetLoader.Builder()
            .setDomain(Shell.ASSET_HOST)
            .addPathHandler("/bundle/", WebViewAssetLoader.InternalStoragePathHandler(this, Shell.bundlesDir(this)))
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            @Suppress("DEPRECATION")
            databaseEnabled = true
            setGeolocationEnabled(true)
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            allowFileAccess = false
            allowContentAccess = true
            cacheMode = WebSettings.LOAD_DEFAULT
            javaScriptCanOpenWindowsAutomatically = false
            userAgentString = "$userAgentString MMPKS-Shell/${Shell.SHELL_VERSION}"
        }

        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                loader.shouldInterceptRequest(request.url)

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url
                if (u.host == Shell.ASSET_HOST) return false
                val s = u.toString()
                if (Shell.servers(this@MainActivity).any { s.startsWith(it) }) return false
                openExternal(s)
                return true
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                recreate()
                return true
            }
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) {
                if (hasPerm("location")) callback.invoke(origin, true, false)
                else { pendingGeo = Pair(origin, callback); ask("geo", "location") }
            }

            override fun onPermissionRequest(request: PermissionRequest) {
                val need = ArrayList<String>()
                request.resources.forEach {
                    if (it == PermissionRequest.RESOURCE_VIDEO_CAPTURE) need.add("camera")
                    if (it == PermissionRequest.RESOURCE_AUDIO_CAPTURE) need.add("microphone")
                }
                runOnUiThread {
                    if (need.all { hasPerm(it) }) request.grant(request.resources)
                    else { pendingWebPerm = request; ask("web", *need.toTypedArray()) }
                }
            }

            override fun onShowFileChooser(view: WebView, cb: ValueCallback<Array<Uri>>, params: WebChromeClient.FileChooserParams): Boolean {
                fileCb?.onReceiveValue(null)
                fileCb = cb
                return try { launchChooser(params); true } catch (e: Exception) { fileCb = null; false }
            }
        }

        web.addJavascriptInterface(Bridge(this), "MDBridge")
        web.setDownloadListener { url, _, _, _, _ -> if (url.startsWith("http")) openExternal(url) }

        onBackPressedDispatcher.addCallback(this) { handleBack() }
        loadApp()
    }

    override fun onResume() {
        super.onResume()
        if (Shell.server(this).isNotEmpty() && System.currentTimeMillis() - lastUpdateCheck > 60_000) checkBundle(false, false)
        try { PeerService.onConfig(this) } catch (e: Exception) { }
    }

    // ---------------------------------------------------------------- ॲप-पान (bundle)
    fun loadApp() {
        val p = Shell.prefs(this)
        val ready = p.getInt("ready_version", 0)
        if (ready > 0 && ready != Shell.bundleVersion(this) && Shell.bundleFile(this, ready).exists()) {
            activate(ready); return
        }
        val v = Shell.bundleVersion(this)
        if (Shell.server(this).isNotEmpty() && v > 0 && Shell.bundleFile(this, v).exists()) {
            web.loadUrl("https://${Shell.ASSET_HOST}/bundle/v$v.html")
        } else {
            web.loadUrl("https://${Shell.ASSET_HOST}/assets/fallback.html")
            if (Shell.server(this).isNotEmpty()) checkBundle(true, false)
        }
    }

    /** ऑफिसकडील सक्रिय आवृत्ती तपासणे; वेगळी असल्यास उतरवून ठेवणे. */
    fun checkBundle(applyNow: Boolean, manual: Boolean) {
        lastUpdateCheck = System.currentTimeMillis()
        io.execute {
            try {
                val active = JSONObject(Shell.request(this, "GET", "/api/bundle/active").body).optInt("version", 0)
                val cur = Shell.bundleVersion(this)
                val bad = Shell.prefs(this).getInt("bad_version", 0)
                if (active <= 0 || active == bad || (active == cur && Shell.bundleFile(this, cur).exists())) {
                    if (manual) toast("ॲप अद्ययावत आहे")
                    if (cur == 0) callJs("MDShellStatus", JSONObject.quote("nobundle"))
                    return@execute
                }
                val html = Shell.request(this, "GET", "/api/bundle/download/$active", timeoutMs = 120000).body
                if (!html.contains(Shell.BUNDLE_MARK) || html.length < 2000) throw IllegalStateException("bad bundle")
                Shell.bundleFile(this, active).writeText(html, Charsets.UTF_8)
                Shell.prefs(this).edit().putInt("ready_version", active).apply()
                runOnUiThread {
                    if (applyNow || cur == 0 || !Shell.bundleFile(this, cur).exists()) activate(active)
                    else web.evaluateJavascript(
                        "(function(){try{return window.MDUpdateReady?String(MDUpdateReady($active)):'now'}catch(e){return 'now'}})()"
                    ) { r -> if ((r ?: "").contains("now")) activate(active) }
                }
            } catch (e: Exception) {
                if (manual) toast("प्रणालीशी संपर्क होत नाही")
                if (Shell.bundleVersion(this) == 0) callJs("MDShellStatus", JSONObject.quote("offline"))
            }
        }
    }

    /** नवी आवृत्ती लागू; ३० सेकंदांत पानाने bundleOk() न कळवल्यास आधीची आवृत्ती परत. */
    fun activate(v: Int) {
        val p = Shell.prefs(this)
        val prev = Shell.bundleVersion(this)
        p.edit().putInt("bundle_version", v).putInt("prev_version", if (prev != v) prev else p.getInt("prev_version", 0))
            .putInt("trial_version", v).remove("ready_version").apply()
        web.loadUrl("https://${Shell.ASSET_HOST}/bundle/v$v.html")
        trialCheck?.let { main.removeCallbacks(it) }
        val r = Runnable {
            if (p.getInt("trial_version", 0) == v) {
                val back = p.getInt("prev_version", 0)
                p.edit().putInt("bad_version", v).remove("trial_version").apply()
                if (back > 0 && back != v && Shell.bundleFile(this, back).exists()) {
                    p.edit().putInt("bundle_version", back).apply()
                    toast("नवीन आवृत्ती सुरू झाली नाही; आधीची आवृत्ती वापरली.")
                    web.loadUrl("https://${Shell.ASSET_HOST}/bundle/v$back.html")
                }
            }
        }
        trialCheck = r
        main.postDelayed(r, 30_000)
    }

    fun bundleOk() {
        val p = Shell.prefs(this)
        p.edit().remove("trial_version").apply()
        trialCheck?.let { main.removeCallbacks(it) }
        val keep = setOf(Shell.bundleVersion(this), p.getInt("prev_version", 0), p.getInt("ready_version", 0))
        Shell.bundlesDir(this).listFiles()?.forEach { f ->
            val n = f.name.removePrefix("v").removeSuffix(".html").toIntOrNull()
            if (n != null && n !in keep) f.delete()
        }
    }

    fun applyReadyUpdate(): Boolean {
        val ready = Shell.prefs(this).getInt("ready_version", 0)
        if (ready > 0 && Shell.bundleFile(this, ready).exists()) { runOnUiThread { activate(ready) }; return true }
        return false
    }

    // ---------------------------------------------------------------- मागे बटण
    private fun handleBack() {
        web.evaluateJavascript(
            "(function(){try{var r=window.MDBack?MDBack():'exit';return typeof r==='string'?r:JSON.stringify(r)}catch(e){return 'exit'}})()"
        ) { raw ->
            val ans = try { JSONArray("[" + (raw ?: "null") + "]").optString(0, "exit") } catch (e: Exception) { "exit" }
            when {
                ans == "handled" -> Unit
                ans.startsWith("{") -> {
                    val o = try { JSONObject(ans) } catch (e: Exception) { JSONObject() }
                    confirmLeave(o.optString("title", "ॲप बंद करायचे?"), o.optString("message", ""),
                        o.optString("ok", "बंद करा"), o.optString("cancel", "थांबा"))
                }
                ans == "pending" -> confirmLeave("माहिती पाठवायची बाकी आहे",
                    "काही नोंदी अजून प्रणालीत जमा झालेल्या नाहीत. ॲप बंद केले तरी त्या फोनवर सुरक्षित राहतात व संपर्क मिळताच जातात.",
                    "बंद करा", "थांबा")
                web.canGoBack() && web.url?.startsWith("https://${Shell.ASSET_HOST}") != true -> web.goBack()
                else -> confirmLeave("ॲप बंद करायचे?", "", "बंद करा", "थांबा")
            }
        }
    }

    private fun confirmLeave(title: String, msg: String, ok: String, cancel: String) {
        if (dialogOpen || isFinishing) return
        dialogOpen = true
        val b = AlertDialog.Builder(this).setTitle(title)
            .setNegativeButton(cancel) { d, _ -> d.dismiss() }
            .setPositiveButton(ok) { _, _ -> moveTaskToBack(true) }
            .setOnDismissListener { dialogOpen = false }
        if (msg.isNotEmpty()) b.setMessage(msg)
        b.show()
    }

    // ---------------------------------------------------------------- परवानग्या
    fun permsFor(name: String): Array<String> = when (name) {
        "location" -> arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        "camera" -> arrayOf(Manifest.permission.CAMERA)
        "microphone" -> arrayOf(Manifest.permission.RECORD_AUDIO)
        "phone" -> arrayOf(Manifest.permission.CALL_PHONE)
        "notifications" -> if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.POST_NOTIFICATIONS) else emptyArray()
        "storage" -> if (Build.VERSION.SDK_INT <= 28) arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE) else emptyArray()
        else -> emptyArray()
    }

    fun hasPerm(name: String): Boolean {
        val list = permsFor(name)
        if (name == "location") return ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        return list.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }
    }

    private fun ask(purpose: String, vararg names: String) {
        val all = names.flatMap { permsFor(it).toList() }.toTypedArray()
        permPurpose = purpose
        if (all.isEmpty()) {
            permLauncher.launch(arrayOf())
            return
        }
        permLauncher.launch(all)
    }

    fun requestPermissionJs(name: String, cb: String) {
        runOnUiThread {
            if (hasPerm(name) || permsFor(name).isEmpty()) callJs(cb, "true")
            else { permJsCb = cb; ask("js", name) }
        }
    }

    fun scan(cb: String, prompt: String) {
        runOnUiThread {
            scanJsCb = cb
            scanLauncher.launch(ScanOptions().apply {
                setPrompt(prompt)
                setBeepEnabled(false)
                setOrientationLocked(true)
                setCaptureActivity(ScanActivity::class.java)
            })
        }
    }

    // ---------------------------------------------------------------- फाईल निवड / कॅमेरा
    private fun launchChooser(params: WebChromeClient.FileChooserParams) {
        val accept = params.acceptTypes.joinToString(",").lowercase()
        val wantsImage = accept.isBlank() || accept.contains("image")
        var camIntent: Intent? = null
        if (wantsImage && hasPerm("camera")) {
            val dir = File(cacheDir, "camera").apply { mkdirs() }
            val f = File(dir, "photo_${System.currentTimeMillis()}.jpg")
            cameraUri = FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
            camIntent = Intent(MediaStore.ACTION_IMAGE_CAPTURE).putExtra(MediaStore.EXTRA_OUTPUT, cameraUri)
                .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } else cameraUri = null
        if (params.isCaptureEnabled && camIntent != null) { fileChooser.launch(camIntent); return }
        val pick = params.createIntent()
        val chooser = Intent.createChooser(pick, "निवडा")
        if (camIntent != null) chooser.putExtra(Intent.EXTRA_INITIAL_INTENTS, arrayOf(camIntent))
        fileChooser.launch(chooser)
    }

    // ---------------------------------------------------------------- बाहेरची ॲप्स
    fun openExternal(url: String) {
        runOnUiThread {
            try {
                val u = url.trim()
                val intent = when {
                    u.startsWith("intent:") -> Intent.parseUri(u, Intent.URI_INTENT_SCHEME)
                    u.startsWith("tel:") -> Intent(Intent.ACTION_DIAL, Uri.parse(u))
                    else -> Intent(Intent.ACTION_VIEW, Uri.parse(u))
                }
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(intent)
            } catch (e: ActivityNotFoundException) {
                toast("हे उघडणारे ॲप या फोनमध्ये नाही")
            } catch (e: Exception) {
                toast("उघडता आले नाही")
            }
        }
    }

    // ---------------------------------------------------------------- मदतनीस
    fun callJs(fn: String, argJson: String) {
        val f = JSONObject.quote(fn)
        runOnUiThread {
            if (::web.isInitialized) web.evaluateJavascript("try{window[$f]&&window[$f]($argJson)}catch(e){}", null)
        }
    }

    fun toast(msg: String) = runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
}
