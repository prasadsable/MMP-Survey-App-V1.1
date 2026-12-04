package com.mmp.kutumb

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * कामाच्या वेळेत चालणारी सेवा: जवळच्या (एकाच WiFi / हॉटस्पॉट / Tailscale) फोनशी बंद पाकिटांची देवाणघेवाण
 * आणि ऑफिस मिळाल्यास सर्व पाकिटे ऑफिसला पोहोचवणे.
 */
class PeerService : Service() {

    companion object {
        @Volatile var running = false
        private const val NOTE_ID = 4711
        private const val SERVICE_TYPE = "_mmpks._tcp."

        fun start(ctx: Context) {
            if (!Peer.enabled(ctx) || !Peer.inWindow(ctx) || running) return
            try { ContextCompat.startForegroundService(ctx, Intent(ctx, PeerService::class.java)) } catch (e: Exception) { }
        }

        fun stop(ctx: Context) {
            try { ctx.stopService(Intent(ctx, PeerService::class.java)) } catch (e: Exception) { }
        }

        /** ॲप-पानाकडून नवी सेटिंग आल्यावर */
        fun onConfig(ctx: Context) {
            if (Peer.enabled(ctx)) { PeerAlarm.schedule(ctx); start(ctx) } else { PeerAlarm.cancel(ctx); stop(ctx) }
        }
    }

    private val pool = Executors.newFixedThreadPool(4)
    private var server: ServerSocket? = null
    private var loop: Thread? = null
    private var nsd: NsdManager? = null
    private var regListener: NsdManager.RegistrationListener? = null
    private var discListener: NsdManager.DiscoveryListener? = null
    private val found = ConcurrentHashMap<String, Long>()     // "host:port" → शेवटचे पाहिले
    @Volatile private var stopping = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel("mmpks_peer", "सिंक सेवा", NotificationManager.IMPORTANCE_LOW))
        }
        val (a, b) = Peer.window(this)
        val pi = PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val note = NotificationCompat.Builder(this, "mmpks_peer")
            .setSmallIcon(android.R.drawable.stat_notify_sync_noanim)
            .setColor(Color.parseColor("#8E1B16"))
            .setContentTitle("कुटुंब सर्वेक्षण — सिंक सुरू")
            .setContentText("नोंदी सुरक्षितपणे पोहोचवल्या जात आहेत · %02d:%02d ते %02d:%02d".format(a / 60, a % 60, b / 60, b % 60))
            .setOngoing(true).setContentIntent(pi).build()
        try {
            ServiceCompat.startForeground(this, NOTE_ID, note,
                if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0)
        } catch (e: Exception) {
            running = false; stopSelf(); return
        }
        startServer()
        startNsd()
        loop = Thread({ runLoop() }, "mmpks-peer-loop").apply { start() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        stopping = true
        running = false
        try { server?.close() } catch (e: Exception) { }
        try { regListener?.let { nsd?.unregisterService(it) } } catch (e: Exception) { }
        try { discListener?.let { nsd?.stopServiceDiscovery(it) } } catch (e: Exception) { }
        loop?.interrupt()
        pool.shutdownNow()
        super.onDestroy()
    }

    private fun runLoop() {
        while (!stopping) {
            if (!Peer.enabled(this) || !Peer.inWindow(this)) {
                PeerAlarm.schedule(this)
                stopSelf()
                return
            }
            try { cycle() } catch (e: Exception) { }
            try { Thread.sleep(Peer.intervalMs(this)) } catch (e: InterruptedException) { return }
        }
    }

    // ---------------------------------------------------------------- एक फेरी
    private fun cycle() {
        Peer.expire(this)
        val cfg = Peer.cfg(this) ?: return
        val port = Peer.port(this)
        val myIps = localIps()
        val targets = LinkedHashSet<String>()
        val now = System.currentTimeMillis()
        found.entries.filter { now - it.value < 3 * 3_600_000L }.forEach { targets.add(it.key) }
        cfg.optJSONArray("peers")?.let { arr -> for (i in 0 until arr.length()) targets.add(arr.optString(i) + ":" + port) }
        var met = 0
        for (t in targets.toList().take(25)) {
            if (myIps.any { t.startsWith("$it:") }) continue
            if (exchange(t)) met++
        }
        pushToOffice()
        val stamp = SimpleDateFormat("dd/MM HH:mm", Locale.US).format(Date())
        Shell.prefs(this).edit().putString("peer_last", stamp + " · " + met + " फोनशी").putInt("peer_seen", met).apply()
    }

    /** ऑफिसला सर्व पाकिटे; ऑफिसची स्वाक्षरी असलेली "पोहोचली" यादी परत. */
    private fun pushToOffice() {
        val ids = Peer.ids(this)
        if (ids.isEmpty()) return
        val cfg = Peer.cfg(this) ?: return
        try {
            for (chunk in ids.chunked(100)) {
                val packets = JSONArray()
                chunk.forEach { id -> Peer.get(this, id)?.let { packets.put(it) } }
                val body = JSONObject().put("packets", packets).put("have", JSONArray(chunk))
                    .put("uuid", cfg.optString("uuid")).toString()
                val r = Shell.request(this, "POST", "/api/relay", body, timeoutMs = 60000)
                if (r.code != 200) return
                Peer.applyAck(this, JSONObject(r.body).optJSONObject("ack"))
            }
        } catch (e: Exception) { }
    }

    /** दुसऱ्या फोनशी देवाणघेवाण (दोन टप्पे). */
    private fun exchange(hostPort: String): Boolean {
        return try {
            val mine = Peer.ids(this)
            val req = JSONObject().put("have", JSONArray(mine)).put("acks", Peer.acks(this)).toString()
            val res = JSONObject(postPeer(hostPort, "/mmpks/sync", req) ?: return false)
            val acks = res.optJSONArray("acks")
            if (acks != null) for (i in 0 until acks.length()) Peer.applyAck(this, acks.optJSONObject(i))
            val pk = res.optJSONArray("packets")
            if (pk != null) for (i in 0 until pk.length()) pk.optJSONObject(i)?.let { Peer.add(this, it, false) }
            val theirs = HashSet<String>()
            res.optJSONArray("have")?.let { a -> for (i in 0 until a.length()) theirs.add(a.optString(i)) }
            val give = JSONArray()
            Peer.ids(this).filter { it !in theirs }.take(200).forEach { id -> Peer.get(this, id)?.let { give.put(it) } }
            if (give.length() > 0) postPeer(hostPort, "/mmpks/give", JSONObject().put("packets", give).toString())
            true
        } catch (e: Exception) { false }
    }

    private fun postPeer(hostPort: String, path: String, body: String): String? {
        val c = URL("http://$hostPort$path").openConnection() as HttpURLConnection
        c.connectTimeout = 4000
        c.readTimeout = 30000
        c.requestMethod = "POST"
        c.doOutput = true
        c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        c.setRequestProperty("X-MMPKS-Auth", Peer.hmac(this, body))
        c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        if (c.responseCode != 200) return null
        return c.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    // ---------------------------------------------------------------- या फोनवरील छोटा सर्वर
    private fun startServer() {
        try {
            val s = ServerSocket(Peer.port(this))
            server = s
            Thread({
                while (!stopping) {
                    val c = try { s.accept() } catch (e: Exception) { break }
                    try { pool.execute { handle(c) } } catch (e: Exception) { try { c.close() } catch (x: Exception) { } }
                }
            }, "mmpks-peer-server").start()
        } catch (e: Exception) { }
    }

    private fun readLine(inp: InputStream): String {
        val b = ByteArrayOutputStream()
        while (true) {
            val x = inp.read()
            if (x < 0 || x == '\n'.code) break
            if (x != '\r'.code) b.write(x)
            if (b.size() > 8192) break
        }
        return b.toString("UTF-8")
    }

    private fun handle(c: Socket) {
        try {
            c.soTimeout = 20000
            val inp = BufferedInputStream(c.getInputStream())
            val first = readLine(inp)
            var len = 0
            var auth = ""
            while (true) {
                val h = readLine(inp)
                if (h.isEmpty()) break
                val i = h.indexOf(':')
                if (i > 0) {
                    val k = h.substring(0, i).trim().lowercase()
                    val v = h.substring(i + 1).trim()
                    if (k == "content-length") len = v.toIntOrNull() ?: 0
                    if (k == "x-mmpks-auth") auth = v
                }
            }
            if (first.startsWith("GET /mmpks/servers")) {
                // नवीन फोनसाठी: फक्त प्रणालीचे पत्ते (माहिती / नोंदी नाहीत)
                reply(c, 200, JSONObject().put("servers", JSONArray(Shell.servers(this))).toString())
                return
            }
            if (len < 0 || len > 20_000_000) { reply(c, 413, "{}"); return }
            val buf = ByteArray(len)
            var got = 0
            while (got < len) { val n = inp.read(buf, got, len - got); if (n < 0) break; got += n }
            val body = String(buf, 0, got, Charsets.UTF_8)
            val expect = Peer.hmac(this, body)
            if (expect.isEmpty() || expect != auth) { reply(c, 403, "{}"); return }
            val path = first.split(" ").getOrNull(1) ?: ""
            val d = JSONObject(body)
            when (path) {
                "/mmpks/sync" -> {
                    val acks = d.optJSONArray("acks")
                    if (acks != null) for (i in 0 until acks.length()) Peer.applyAck(this, acks.optJSONObject(i))
                    val theirs = HashSet<String>()
                    d.optJSONArray("have")?.let { a -> for (i in 0 until a.length()) theirs.add(a.optString(i)) }
                    val mine = Peer.ids(this)
                    val out = JSONArray()
                    mine.filter { it !in theirs }.take(200).forEach { id -> Peer.get(this, id)?.let { out.put(it) } }
                    reply(c, 200, JSONObject().put("have", JSONArray(mine)).put("packets", out).put("acks", Peer.acks(this)).toString())
                }
                "/mmpks/give" -> {
                    var n = 0
                    val pk = d.optJSONArray("packets")
                    if (pk != null) for (i in 0 until pk.length()) pk.optJSONObject(i)?.let { if (Peer.add(this, it, false)) n++ }
                    reply(c, 200, JSONObject().put("ok", true).put("added", n).toString())
                }
                else -> reply(c, 404, "{}")
            }
        } catch (e: Exception) {
        } finally {
            try { c.close() } catch (e: Exception) { }
        }
    }

    private fun reply(c: Socket, code: Int, body: String) {
        val b = body.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $code OK\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${b.size}\r\nConnection: close\r\n\r\n"
        val o = c.getOutputStream()
        o.write(head.toByteArray(Charsets.US_ASCII))
        o.write(b)
        o.flush()
    }

    // ---------------------------------------------------------------- जवळचे फोन शोधणे (एकाच WiFi / हॉटस्पॉटवर)
    private fun startNsd() {
        try {
            val m = getSystemService(Context.NSD_SERVICE) as NsdManager
            nsd = m
            val info = NsdServiceInfo().apply {
                serviceName = "mmpks-" + Shell.uuid(this@PeerService).take(8)
                serviceType = SERVICE_TYPE
                port = Peer.port(this@PeerService)
            }
            val rl = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(si: NsdServiceInfo) {}
                override fun onRegistrationFailed(si: NsdServiceInfo, err: Int) {}
                override fun onServiceUnregistered(si: NsdServiceInfo) {}
                override fun onUnregistrationFailed(si: NsdServiceInfo, err: Int) {}
            }
            regListener = rl
            m.registerService(info, NsdManager.PROTOCOL_DNS_SD, rl)
            val myName = info.serviceName
            val dl = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(t: String) {}
                override fun onDiscoveryStopped(t: String) {}
                override fun onStartDiscoveryFailed(t: String, err: Int) {}
                override fun onStopDiscoveryFailed(t: String, err: Int) {}
                override fun onServiceLost(si: NsdServiceInfo) {}
                override fun onServiceFound(si: NsdServiceInfo) {
                    if (si.serviceName == myName || !si.serviceName.startsWith("mmpks-")) return
                    resolveLater(si)
                }
            }
            discListener = dl
            m.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, dl)
        } catch (e: Exception) { }
    }

    private val resolveLock = Object()

    private fun resolveLater(si: NsdServiceInfo) {
        try {
            pool.execute {
                synchronized(resolveLock) {
                    val done = Object()
                    try {
                        @Suppress("DEPRECATION")
                        nsd?.resolveService(si, object : NsdManager.ResolveListener {
                            override fun onResolveFailed(s: NsdServiceInfo, err: Int) { synchronized(done) { done.notifyAll() } }
                            override fun onServiceResolved(s: NsdServiceInfo) {
                                @Suppress("DEPRECATION")
                                val h: InetAddress? = s.host
                                if (h != null && h.hostAddress != null && !h.hostAddress!!.contains(':')) found[h.hostAddress!! + ":" + s.port] = System.currentTimeMillis()
                                synchronized(done) { done.notifyAll() }
                            }
                        })
                        synchronized(done) { done.wait(5000) }
                    } catch (e: Exception) { }
                }
            }
        } catch (e: Exception) { }
    }

    private fun localIps(): List<String> = try {
        NetworkInterface.getNetworkInterfaces().toList().flatMap { ni -> ni.inetAddresses.toList() }
            .filter { !it.isLoopbackAddress && it.hostAddress?.contains(':') == false }.mapNotNull { it.hostAddress }
    } catch (e: Exception) { emptyList() }
}

/** कामाच्या वेळेच्या सुरुवातीला सेवा सुरू करणारा गजर */
object PeerAlarm {
    private fun pi(ctx: Context) = PendingIntent.getBroadcast(ctx, 7, Intent(ctx, PeerReceiver::class.java).setAction("com.mmp.kutumb.PEER_START"),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    fun schedule(ctx: Context) {
        if (!Peer.enabled(ctx)) return
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val t = Peer.nextStart(ctx)
        try {
            if (Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms()) am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, t, pi(ctx))
            else am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, t, pi(ctx))
        } catch (e: Exception) {
            try { am.set(AlarmManager.RTC_WAKEUP, t, pi(ctx)) } catch (x: Exception) { }
        }
    }

    fun cancel(ctx: Context) {
        try { (ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager).cancel(pi(ctx)) } catch (e: Exception) { }
    }
}

/** फोन सुरू झाल्यावर / गजर वाजल्यावर */
class PeerReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        PeerAlarm.schedule(ctx)
        PeerService.start(ctx)
    }
}
