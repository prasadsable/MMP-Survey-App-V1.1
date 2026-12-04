package com.mmp.kutumb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.URL
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * प्रणाली (PC सर्वर) आपोआप शोधणे — QR शिवाय.
 *  1) फोन ज्या WiFi / हॉटस्पॉट नेटवर्कवर आहे त्यातील सर्व पत्त्यांवर प्रणालीचा पोर्ट तपासणे.
 *  2) जवळच्या ॲप-फोनकडून (फोन-ते-फोन सेवा) प्रणालीचे पत्ते विचारणे.
 * सापडलेला प्रत्येक पत्ता /api/ping ने खात्री करूनच परत दिला जातो.
 */
object Discovery {
    const val PORT = 8100
    private const val PEER_TYPE = "_mmpks._tcp."

    private fun get(url: String, timeout: Int): String? = try {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = timeout
        c.readTimeout = timeout
        c.requestMethod = "GET"
        val code = c.responseCode
        val t = if (code == 200) c.inputStream.bufferedReader(Charsets.UTF_8).readText() else null
        c.disconnect()
        t
    } catch (e: Exception) { null }

    /** हा पत्ता खरोखर कुटुंब सर्वेक्षण प्रणाली आहे का */
    fun verify(base: String): Boolean {
        val t = get(base.trimEnd('/') + "/api/ping", 2500) ?: return false
        return try { val o = JSONObject(t); o.optBoolean("ok") && o.optString("app") == "MMPKS" } catch (e: Exception) { false }
    }

    private fun localNets(): List<IntArray> {
        val out = ArrayList<IntArray>()
        try {
            for (ni in Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp || ni.isLoopback) continue
                val n = ni.name.lowercase()
                if (n.startsWith("rmnet") || n.startsWith("ccmni") || n.startsWith("dummy") || n.startsWith("tun")) continue
                for (ia in ni.interfaceAddresses) {
                    val a = ia.address
                    if (a is Inet4Address && a.isSiteLocalAddress) {
                        val b = a.address
                        out.add(intArrayOf(b[0].toInt() and 255, b[1].toInt() and 255, b[2].toInt() and 255, b[3].toInt() and 255))
                    }
                }
            }
        } catch (e: Exception) { }
        return out
    }

    /** नेटवर्कमधील (/24) सर्व पत्त्यांवर प्रणालीचा पोर्ट */
    private fun sweep(found: MutableSet<String>, deadline: Long) {
        val nets = localNets()
        if (nets.isEmpty()) return
        val pool = Executors.newFixedThreadPool(48)
        val seen = HashSet<String>()
        for (n in nets) {
            val pre = "${n[0]}.${n[1]}.${n[2]}."
            if (!seen.add(pre)) continue
            val order = (1..254).sortedBy { if (it == 1 || it == 2 || it in 100..120) 0 else 1 }
            for (h in order) {
                if (h == n[3]) continue
                val ip = pre + h
                pool.execute {
                    if (System.currentTimeMillis() > deadline || found.isNotEmpty()) return@execute
                    try {
                        Socket().use { s -> s.connect(InetSocketAddress(ip, PORT), 400) }
                        val base = "http://$ip:$PORT"
                        if (verify(base)) synchronized(found) { found.add(base) }
                    } catch (e: Exception) { }
                }
            }
        }
        pool.shutdown()
        try { pool.awaitTermination(Math.max(1000L, deadline - System.currentTimeMillis()), TimeUnit.MILLISECONDS) } catch (e: Exception) { }
        pool.shutdownNow()
    }

    /** जवळच्या ॲप-फोनकडून प्रणालीचे पत्ते */
    private fun askPeers(ctx: Context, found: MutableSet<String>, waitMs: Long) {
        val nsd = ctx.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        val wifi = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val lock = try { wifi?.createMulticastLock("mmpks-find")?.apply { setReferenceCounted(false); acquire() } } catch (e: Exception) { null }
        val peers = Collections.synchronizedList(ArrayList<Pair<String, Int>>())
        val done = CountDownLatch(1)
        val dl = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(t: String?, e: Int) { done.countDown() }
            override fun onStopDiscoveryFailed(t: String?, e: Int) {}
            override fun onDiscoveryStarted(t: String?) {}
            override fun onDiscoveryStopped(t: String?) {}
            override fun onServiceLost(s: NsdServiceInfo?) {}
            override fun onServiceFound(s: NsdServiceInfo?) {
                if (s == null) return
                try {
                    @Suppress("DEPRECATION")
                    nsd.resolveService(s, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(si: NsdServiceInfo?, e: Int) {}
                        override fun onServiceResolved(si: NsdServiceInfo?) {
                            val h = si?.host?.hostAddress ?: return
                            peers.add(Pair(h, si.port))
                        }
                    })
                } catch (e: Exception) { }
            }
        }
        try { nsd.discoverServices(PEER_TYPE, NsdManager.PROTOCOL_DNS_SD, dl) } catch (e: Exception) { lock?.release(); return }
        try { done.await(waitMs, TimeUnit.MILLISECONDS) } catch (e: Exception) { }
        try { nsd.stopServiceDiscovery(dl) } catch (e: Exception) { }
        try { lock?.release() } catch (e: Exception) { }
        for ((h, p) in peers.toList()) {
            val host = if (h.contains(":")) "[$h]" else h
            val t = get("http://$host:$p/mmpks/servers", 2500) ?: continue
            try {
                val arr = JSONObject(t).optJSONArray("servers") ?: continue
                for (i in 0 until arr.length()) {
                    val u = arr.optString(i).trim().trimEnd('/')
                    if (u.startsWith("http") && verify(u)) synchronized(found) { found.add(u) }
                }
            } catch (e: Exception) { }
            if (found.isNotEmpty()) break
        }
    }

    /** दोन्ही पद्धती एकाच वेळी; पहिला खात्रीशीर पत्ता मिळताच थांबते. */
    fun find(ctx: Context, maxMs: Long = 14000): List<String> {
        val found = Collections.synchronizedSet(LinkedHashSet<String>())
        // आधी माहीत असलेले पत्ते
        for (u in Shell.servers(ctx)) if (verify(u)) found.add(u)
        if (found.isNotEmpty()) return found.toList()
        val deadline = System.currentTimeMillis() + maxMs
        val t1 = Thread { sweep(found, deadline) }
        val t2 = Thread { askPeers(ctx, found, Math.min(6000L, maxMs / 2)) }
        t1.start(); t2.start()
        while (System.currentTimeMillis() < deadline && found.isEmpty() && (t1.isAlive || t2.isAlive)) {
            try { Thread.sleep(200) } catch (e: Exception) { break }
        }
        return synchronized(found) { found.toList() }
    }

    fun toJson(list: List<String>): String = JSONObject().put("ok", list.isNotEmpty()).put("servers", JSONArray(list)).toString()
}
