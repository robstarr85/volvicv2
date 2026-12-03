package de.volvic.dealfinder

import android.Manifest
import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.widget.*
import androidx.work.*
import java.util.concurrent.TimeUnit

class MainActivity : Activity() {
    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        val prefs = getSharedPreferences("p", MODE_PRIVATE)

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 96, 48, 48) }
        root.addView(TextView(this).apply { text = "Volvic Deal Finder"; textSize = 26f })
        root.addView(TextView(this).apply { text = "Benachrichtigen ab Preis pro Flasche (€):" })
        val limit = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(prefs.getFloat("limit", 1.25f).toString())
        }
        root.addView(limit)
        root.addView(TextView(this).apply { text = "Postleitzahl (Angebote hängen vom Markt vor Ort ab):" })
        val zip = EditText(this).apply { inputType = InputType.TYPE_CLASS_NUMBER; setText(prefs.getString("zip", "99310")) }
        root.addView(zip)
        val btn = Button(this).apply { text = "Speichern & jetzt prüfen" }
        root.addView(btn)
        val status = TextView(this).apply { text = prefs.getString("status", "Noch nicht geprüft"); setPadding(0, 24, 0, 0) }
        root.addView(status)
        val out = TextView(this).apply { setPadding(0, 24, 0, 0) }
        root.addView(ScrollView(this).apply { addView(out) })
        setContentView(root)

        btn.setOnClickListener {
            val v = limit.text.toString().replace(',', '.').toFloatOrNull() ?: return@setOnClickListener
            val z = zip.text.toString().trim().takeIf { it.length == 5 } ?: return@setOnClickListener
            prefs.edit().putFloat("limit", v).putString("zip", z).apply()
            status.text = "Prüfe …"; out.text = ""
            Thread {
                val r = try { DealChecker.check(this, true) } catch (e: Exception) { CheckResult(emptyList(), "Fehler: ${e.message}") }
                runOnUiThread {
                    status.text = r.status
                    out.text = if (r.deals.isEmpty()) "Aktuell keine Volvic-Tee-Zero-Angebote gefunden."
                    else r.deals.joinToString("\n\n") { it.line() }
                }
            }.start()
        }

        val req = PeriodicWorkRequestBuilder<DealWorker>(3, TimeUnit.HOURS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build()
        WorkManager.getInstance(this).enqueueUniquePeriodicWork("deals", ExistingPeriodicWorkPolicy.UPDATE, req)
    }
}
