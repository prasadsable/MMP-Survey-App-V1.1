package com.mmp.kutumb

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Calendar
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * फोन-ते-फोन साठा: इतर फोनच्या कूटबद्ध (बंद) नोंदी. येथे कोणतीही नोंद उघडली जात नाही —
 * फक्त पाठवणाऱ्या फोनची स्वाक्षरी तपासली जाते आणि ऑफिसच्या स्वाक्षरीत "पोहोचली" असे आल्यावर प्रत पुसली जाते.
 */
object Peer {
    private val ID_RE = Regex("^[A-Za-z0-9_-]{6,80}$")
    private const val MAX_PACKETS = 4000
    private const val KEEP_DAYS = 90L

    fun dir(ctx: Context) = File(ctx.filesDir, "peer").apply { mkdirs() }

    fun cfg(ctx: Context): JSONObject? = try {
        val t = Shell.prefs(ctx).getString("peer_cfg", "") ?: ""
        if (t.isEmpty()) null else JSONObject(t)
    } catch (e: Exception) { null }

    fun enabled(ctx: Context): Boolean = cfg(ctx)?.optBoolean("enabled", false) == true

    fun port(ctx: Context): Int = cfg(ctx)?.optInt("port", 47812) ?: 47812

    fun intervalMs(ctx: Context): Long = maxOf(1, cfg(ctx)?.optInt("interval", 1) ?: 1) * 60_000L

    private fun minutes(t: String, dflt: Int): Int = try {
        val p = t.split(":"); p[0].toInt() * 60 + p[1].toInt()
    } catch (e: Exception) { dflt }

    fun window(ctx: Context): Pair<Int, Int> {
        val c = cfg(ctx)
        return Pair(minutes(c?.optString("start", "10:00") ?: "10:00", 600), minutes(c?.optString("end", "17:00") ?: "17:00", 1020))
    }

    fun inWindow(ctx: Context): Boolean {
        val (a, b) = window(ctx)
        val now = Calendar.getInstance().let { it.get(Calendar.HOUR_OF_DAY) * 60 + it.get(Calendar.MINUTE) }
        return if (a <= b) now in a until b else (now >= a || now < b)
    }

    /** पुढील सुरुवातीची वेळ (millis) */
    fun nextStart(ctx: Context): Long {
        val (a, _) = window(ctx)
        val c = Calendar.getInstance()
        c.set(Calendar.HOUR_OF_DAY, a / 60); c.set(Calendar.MINUTE, a % 60); c.set(Calendar.SECOND, 5); c.set(Calendar.MILLISECOND, 0)
        if (c.timeInMillis <= System.currentTimeMillis()) c.add(Calendar.DAY_OF_YEAR, 1)
        return c.timeInMillis
    }

    // ---------------------------------------------------------------- साठा
    private fun file(ctx: Context, id: String) = File(dir(ctx), "$id.pkt")

    fun ids(ctx: Context): List<String> =
        dir(ctx).listFiles()?.filter { it.name.endsWith(".pkt") }?.map { it.name.removeSuffix(".pkt") } ?: emptyList()

    fun get(ctx: Context, id: String): JSONObject? = try { JSONObject(file(ctx, id).readText(Charsets.UTF_8)) } catch (e: Exception) { null }

    @Synchronized
    fun add(ctx: Context, p: JSONObject, own: Boolean): Boolean {
        val id = p.optString("id")
        if (!ID_RE.matches(id) || p.toString().length > 300_000) return false
        for (k in listOf("eph", "iv", "ct", "sig", "at", "dev")) if (p.optString(k).isEmpty()) return false
        if (file(ctx, id).exists() || acked(ctx).has(id)) return false
        if (!own) {
            val key = cfg(ctx)?.optJSONObject("keys")?.optString(p.optString("dev"), "") ?: ""
            if (key.isEmpty() || !verifyPacket(key, p)) return false
            if (ids(ctx).size >= MAX_PACKETS) return false
        }
        file(ctx, id).writeText(p.toString(), Charsets.UTF_8)
        if (own) {
            val o = ownSet(ctx); o.put(id, System.currentTimeMillis())
            Shell.prefs(ctx).edit().putString("peer_own", o.toString()).apply()
        }
        return true
    }

    private fun ownSet(ctx: Context): JSONObject = try { JSONObject(Shell.prefs(ctx).getString("peer_own", "{}") ?: "{}") } catch (e: Exception) { JSONObject() }

    fun ownCount(ctx: Context): Int { val o = ownSet(ctx); return ids(ctx).count { o.has(it) } }

    private fun ackedFile(ctx: Context) = File(dir(ctx), "acked.json")

    @Synchronized
    fun acked(ctx: Context): JSONObject = try { JSONObject(ackedFile(ctx).readText()) } catch (e: Exception) { JSONObject() }

    /** ऑफिसची स्वाक्षरी असलेली "पोहोचली" यादी: स्वाक्षरी खरी असल्यासच प्रती पुसणे. */
    @Synchronized
    fun applyAck(ctx: Context, ack: JSONObject?): Int {
        if (ack == null) return 0
        val sign = cfg(ctx)?.optJSONObject("relay")?.optString("sign", "") ?: ""
        val arr = ack.optJSONArray("ids") ?: return 0
        val list = (0 until arr.length()).map { arr.optString(it) }
        val data = list.joinToString(",") + "|" + ack.optString("at")
        if (sign.isEmpty() || !verify(sign, data, b64d(ack.optString("sig")))) return 0
        val a = acked(ctx)
        val now = System.currentTimeMillis()
        var n = 0
        for (id in list) {
            if (file(ctx, id).delete()) n++
            a.put(id, now)
        }
        val keys = a.keys().asSequence().toList()
        for (k in keys) if (now - a.optLong(k) > KEEP_DAYS * 86_400_000L) a.remove(k)
        ackedFile(ctx).writeText(a.toString())
        val tokens = acks(ctx)
        tokens.put(ack)
        val keep = JSONArray()
        for (i in maxOf(0, tokens.length() - 20) until tokens.length()) keep.put(tokens.get(i))
        Shell.prefs(ctx).edit().putString("peer_acks", keep.toString()).apply()
        return n
    }

    fun acks(ctx: Context): JSONArray = try { JSONArray(Shell.prefs(ctx).getString("peer_acks", "[]")) } catch (e: Exception) { JSONArray() }

    fun expire(ctx: Context) {
        val lim = System.currentTimeMillis() - KEEP_DAYS * 86_400_000L
        dir(ctx).listFiles()?.filter { it.name.endsWith(".pkt") && it.lastModified() < lim }?.forEach { it.delete() }
    }

    // ---------------------------------------------------------------- स्वाक्षरी
    fun b64d(s: String): ByteArray = try { Base64.decode(s, Base64.DEFAULT) } catch (e: Exception) { ByteArray(0) }

    private fun pub(b64: String): PublicKey = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(b64d(b64)))

    private fun derInt(b: ByteArray): ByteArray {
        var i = 0
        while (i < b.size - 1 && b[i].toInt() == 0) i++
        var v = b.copyOfRange(i, b.size)
        if ((v[0].toInt() and 0x80) != 0) v = byteArrayOf(0) + v
        return byteArrayOf(2, v.size.toByte()) + v
    }

    /** WebCrypto (r||s, 64 बाइट) → DER */
    fun toDer(sig: ByteArray): ByteArray {
        if (sig.size != 64) return sig
        val body = derInt(sig.copyOfRange(0, 32)) + derInt(sig.copyOfRange(32, 64))
        return byteArrayOf(0x30, body.size.toByte()) + body
    }

    fun verify(pubB64: String, data: String, sig: ByteArray): Boolean = try {
        val v = Signature.getInstance("SHA256withECDSA")
        v.initVerify(pub(pubB64))
        v.update(data.toByteArray(Charsets.UTF_8))
        v.verify(toDer(sig))
    } catch (e: Exception) { false }

    fun verifyPacket(pubB64: String, p: JSONObject): Boolean {
        val data = listOf("id", "dev", "at", "eph", "iv", "ct").joinToString("|") { p.optString(it) }
        return verify(pubB64, data, b64d(p.optString("sig")))
    }

    /** फोन-ते-फोन संदेशांसाठी संस्थेची किल्ली (ऑफिसकडून मिळते, APK मध्ये नाही) */
    fun hmac(ctx: Context, body: String): String {
        val key = cfg(ctx)?.optString("netKey", "") ?: ""
        if (key.isEmpty()) return ""
        val m = Mac.getInstance("HmacSHA256")
        m.init(SecretKeySpec(key.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return m.doFinal(body.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    fun status(ctx: Context): JSONObject = JSONObject()
        .put("running", PeerService.running)
        .put("enabled", enabled(ctx))
        .put("inWindow", inWindow(ctx))
        .put("pool", ids(ctx).size)
        .put("own", ownCount(ctx))
        .put("last", Shell.prefs(ctx).getString("peer_last", "") ?: "")
        .put("peers", Shell.prefs(ctx).getInt("peer_seen", 0))
}
