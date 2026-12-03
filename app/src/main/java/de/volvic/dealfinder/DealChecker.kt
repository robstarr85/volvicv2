package de.volvic.dealfinder

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import androidx.work.Worker
import androidx.work.WorkerParameters
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.time.Instant
import java.util.Date
import java.util.Locale

data class Deal(val title: String, val link: String, val perBottle: Double, val retailer: String,
                val pack: Int?, val until: String, val key: String) {
    fun line() = "%.2f € pro Flasche · %s · %s\n%s%s".format(perBottle, retailer.ifBlank { "?" },
        if (pack != null) "${pack}er-Packung" else "Packungsgröße unklar", title,
        if (until.isNotBlank()) "\ngültig bis $until" else "")
}
class CheckResult(val deals: List<Deal>, val status: String)

object DealChecker {
    private const val QUERY = "Volvic Tee Zero"
    // Letzte Rettung, falls die Schluessel nicht von der Webseite gelesen werden koennen.
    private const val FB_API = "8Kk+pmbf7TgJ9nVj2cXeA7P5zBGv8iuutVVMRfOfvNE="
    private const val FB_CLIENT = "WU/RH+PMGDi+gkZer3WbMelt6zcYHSTytNB7VpTia90="

    private val priceRe = Regex("""(\d{1,3}(?:[.,]\d{1,2})?)\s*(?:€|EUR)""", RegexOption.IGNORE_CASE)
    private val packRes = listOf(
        Regex("""(\d+)\s*[x×]\s*\d+(?:[.,]\d+)?\s*-?\s*(?:l|ml)\b""", RegexOption.IGNORE_CASE),
        Regex("""(\d+)\s*er\b""", RegexOption.IGNORE_CASE),
        Regex("""(\d+)\s*(?:flaschen|fl\b)""", RegexOption.IGNORE_CASE))

    fun perBottle(text: String, price: Double): Pair<Double, Int?> {
        val n = packRes.firstNotNullOfOrNull { it.find(text)?.groupValues?.get(1)?.toIntOrNull() }
            ?.takeIf { it in 2..48 }
        return Pair(price / (n ?: 1), n)
    }

    private fun open(url: String, h: Map<String, String> = emptyMap()): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) VolvicDealFinder")
        h.forEach { (k, v) -> c.setRequestProperty(k, v) }
        c.connectTimeout = 15000; c.readTimeout = 20000
        return c
    }

    // Marktguru-Schluessel frisch von der Startseite lesen (selbstheilend bei Rotation).
    private fun refreshKeys(p: SharedPreferences): Pair<String, String>? {
        val c = open("https://www.marktguru.de/")
        if (c.responseCode != 200) return null
        val html = c.inputStream.bufferedReader().use { it.readText() }
            .replace("\\/", "/").replace("\\u002F", "/").replace("\\u002B", "+")
        val a = Regex("\"x_apikey\"\\s*:\\s*\"([^\"]+)\"").find(html)?.groupValues?.get(1)
        val k = Regex("\"x_clientkey\"\\s*:\\s*\"([^\"]+)\"").find(html)?.groupValues?.get(1)
        if (a == null || k == null) return null
        p.edit().putString("apikey", a).putString("clientkey", k).apply()
        return a to k
    }

    private fun expired(until: String) =
        runCatching { Instant.parse(until).isBefore(Instant.now()) }.getOrDefault(false)

    private fun marktguru(p: SharedPreferences, zip: String): List<Deal> {
        var keys = (p.getString("apikey", null) ?: FB_API) to (p.getString("clientkey", null) ?: FB_CLIENT)
        var refreshed = false
        while (true) {
            val url = "https://api.marktguru.de/api/v1/offers/search?as=web&limit=50&offset=0" +
                "&q=${URLEncoder.encode(QUERY, "UTF-8")}&zipCode=$zip"
            val c = open(url, mapOf("x-apikey" to keys.first, "x-clientkey" to keys.second))
            val code = c.responseCode
            if (code == 401 || code == 403) {
                if (refreshed) throw IOException("Zugangsschlüssel abgelehnt (HTTP $code)")
                keys = refreshKeys(p) ?: throw IOException("neue Schlüssel nicht auffindbar")
                refreshed = true; continue
            }
            if (code != 200) throw IOException("HTTP $code")
            return parseOffers(c.inputStream.bufferedReader().use { it.readText() })
        }
    }

    private fun parseOffers(body: String): List<Deal> {
        val arr = JSONObject(body).optJSONArray("results") ?: throw IOException("unerwartetes Antwortformat")
        val out = mutableListOf<Deal>()
        for (i in 0 until arr.length()) {
            val r = arr.getJSONObject(i)
            val price = r.optDouble("price", Double.NaN); if (price.isNaN()) continue
            val title = "${r.optJSONObject("brand")?.optString("name") ?: ""} ${r.optJSONObject("product")?.optString("name") ?: ""}".trim()
            val text = "$title ${r.optString("description")}".trim()
            if (!text.contains("volvic", true) || !text.contains("tee", true)) continue
            val until = r.optJSONArray("validityDates")?.optJSONObject(0)?.optString("to") ?: ""
            if (expired(until)) continue
            val shop = r.optJSONArray("advertisers")?.optJSONObject(0)?.optString("name") ?: ""
            val (pb, n) = perBottle(text, price)
            out += Deal(text, "", pb, shop, n, until.take(10), "mg|${r.optString("id")}|$price")
        }
        return out
    }

    // Zweitquelle; Ausfall wird ignoriert.
    private fun mydealz(): List<Deal> {
        val xml = open("https://www.mydealz.de/rss/search?q=volvic+tee+zero").inputStream.bufferedReader().use { it.readText() }
        return Regex("<item>(.*?)</item>", RegexOption.DOT_MATCHES_ALL).findAll(xml).mapNotNull { m ->
            val b = m.groupValues[1]
            fun tag(t: String) = Regex("<$t>(?:<!\\[CDATA\\[)?(.*?)(?:]]>)?</$t>", RegexOption.DOT_MATCHES_ALL)
                .find(b)?.groupValues?.get(1)?.trim() ?: ""
            val title = tag("title"); val link = tag("link")
            if (!title.contains("volvic", true) || !title.contains("tee", true)) return@mapNotNull null
            val price = priceRe.find(title)?.groupValues?.get(1)?.replace(',', '.')?.toDoubleOrNull() ?: return@mapNotNull null
            val (pb, n) = perBottle(title, price)
            Deal(title, link, pb, "mydealz", n, "", "dz|$link")
        }.toList()
    }

    fun check(ctx: Context, notify: Boolean): CheckResult {
        val p = ctx.getSharedPreferences("p", Context.MODE_PRIVATE)
        val limit = p.getFloat("limit", 1.25f).toDouble()
        val zip = p.getString("zip", "99310")!!
        val seen = p.getStringSet("seen", emptySet())!!.toMutableSet()
        val all = mutableListOf<Deal>()
        val status: String
        try {
            all += marktguru(p, zip)
            p.edit().putInt("fails", 0).apply()
            status = "Marktguru OK (PLZ $zip)"
        } catch (e: Exception) {
            val f = p.getInt("fails", 0) + 1
            p.edit().putInt("fails", f).apply()
            status = "Marktguru FEHLER: ${e.message} (Fehlversuch $f)"
            // Wichtig: Dauerhafter Ausfall darf nicht wie "keine Angebote" aussehen.
            if (notify && f == 3) push(ctx, 1, "Volvic Deal Finder: Datenquelle gestört",
                "Marktguru antwortet seit 3 Prüfungen nicht korrekt (${e.message}). Es werden evtl. Angebote verpasst.", "")
        }
        try { all += mydealz() } catch (_: Exception) {}

        val deals = all.distinctBy { it.key }.sortedBy { it.perBottle }
        if (notify) deals.filter { it.perBottle <= limit && it.key !in seen }.forEach {
            push(ctx, it.key.hashCode(), "Volvic Tee Zero: %.2f € pro Flasche".format(it.perBottle), it.line(), it.link)
            seen += it.key
        }
        val now = SimpleDateFormat("dd.MM. HH:mm", Locale.GERMANY).format(Date())
        p.edit().putStringSet("seen", seen).putString("status", "$status · geprüft $now").apply()
        return CheckResult(deals, "$status · geprüft $now")
    }

    private fun push(ctx: Context, id: Int, title: String, text: String, link: String) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26)
            nm.createNotificationChannel(NotificationChannel("deals", "Deals", NotificationManager.IMPORTANCE_HIGH))
        val intent = if (link.isBlank()) Intent(ctx, MainActivity::class.java)
                     else Intent(Intent.ACTION_VIEW, Uri.parse(link))
        val pi = PendingIntent.getActivity(ctx, id, intent, PendingIntent.FLAG_IMMUTABLE)
        nm.notify(id, android.app.Notification.Builder(ctx, "deals")
            .setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle(title).setContentText(text)
            .setStyle(android.app.Notification.BigTextStyle().bigText(text))
            .setContentIntent(pi).setAutoCancel(true).build())
    }
}

class DealWorker(ctx: Context, p: WorkerParameters) : Worker(ctx, p) {
    override fun doWork(): Result { DealChecker.check(applicationContext, true); return Result.success() }
}
