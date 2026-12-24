package com.mohamedbadr.mbnetboost

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.mohamedbadr.mbnetboost.databinding.ActivityMainBinding
import com.mohamedbadr.mbnetboost.databinding.ItemServerBinding
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val rows = LinkedHashMap<String, ItemServerBinding>()

    private var selected: DnsServer = DnsBenchmark.servers[0]
    private var pickedByUser = false
    private var benchmarking = false
    private var lastVpnRender: String? = null

    private val vpnPermission =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) startVpn()
            else toast("من غير موافقتك على الـVPN مش هيشتغل.")
        }

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val ticker = object : Runnable {
        override fun run() {
            renderVpn()
            main.postDelayed(this, 1000)
        }
    }

    override fun attachBaseContext(newBase: Context) {
        val locale = Locale("ar")
        Locale.setDefault(locale)
        val configuration = Configuration(newBase.resources.configuration)
        configuration.setLocale(locale)
        configuration.setLayoutDirection(locale)
        super.attachBaseContext(newBase.createConfigurationContext(configuration))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        buildServerRows()
        binding.tvTips.text = TIPS
        binding.tvVersion.text = "الإصدار " + versionName()

        binding.btnBenchmark.setOnClickListener { runBenchmark() }
        binding.btnVpn.setOnClickListener { toggleVpn() }
        binding.btnRefresh.setOnClickListener { refreshDevice() }
        binding.btnFreeFire.setOnClickListener { openGame(PACKAGE_FREE_FIRE, "فري فاير") }
        binding.btnFreeFireMax.setOnClickListener { openGame(PACKAGE_FREE_FIRE_MAX, "فري فاير ماكس") }
        binding.tvPhone.setOnClickListener { dial() }

        binding.btnWifi.setOnClickListener { openSettings(Settings.ACTION_WIFI_SETTINGS) }
        binding.btnBatterySettings.setOnClickListener {
            if (!openSettings(Settings.ACTION_BATTERY_SAVER_SETTINGS)) openSettings(Settings.ACTION_SETTINGS)
        }
        binding.btnApps.setOnClickListener { openSettings(Settings.ACTION_APPLICATION_SETTINGS) }
        binding.btnDisplay.setOnClickListener { openSettings(Settings.ACTION_DISPLAY_SETTINGS) }
        binding.btnSystem.setOnClickListener { openSettings(Settings.ACTION_SETTINGS) }

        askNotificationPermission()
        renderSelection()
        renderVpn()
    }

    override fun onResume() {
        super.onResume()
        VpnState.addListener(vpnListener)
        renderVpn()
        refreshDevice()
        refreshGames()
        main.post(ticker)
    }

    override fun onPause() {
        main.removeCallbacks(ticker)
        VpnState.removeListener(vpnListener)
        super.onPause()
    }

    // ---------------------------------------------------------------- servers

    private fun buildServerRows() {
        for (server in DnsBenchmark.servers) {
            val row = ItemServerBinding.inflate(layoutInflater, binding.serverList, false)
            row.tvServerName.text = server.name
            row.tvServerIp.text = server.ip + " · " + server.note
            row.root.setOnClickListener {
                selected = server
                pickedByUser = true
                renderSelection()
            }
            binding.serverList.addView(row.root)
            rows[server.ip] = row
        }
    }

    private fun renderSelection() {
        for ((ip, row) in rows) {
            val isSelected = ip == selected.ip
            row.cardServer.strokeColor = ContextCompat.getColor(
                this,
                if (isSelected) R.color.accent else R.color.stroke
            )
            row.cardServer.strokeWidth = if (isSelected) dp(2) else dp(1)
        }
        binding.tvSelectedDns.text = "المختار: " + selected.name + " (" + selected.ip + ")"
    }

    private fun runBenchmark() {
        if (benchmarking) return
        benchmarking = true
        binding.btnBenchmark.isEnabled = false
        binding.tvBenchmarkStatus.text = "بنقيس دلوقتي: استعلامات DNS حقيقية للسيرفرات التلاتة..."
        for (row in rows.values) {
            row.tvAvg.text = "…"
            row.tvMin.text = "…"
            row.tvJitter.text = "…"
            row.tvLoss.text = "…"
            row.tvServerBadge.visibility = View.GONE
        }
        worker.execute {
            val results = try {
                DnsBenchmark.measureAll(ROUNDS)
            } catch (e: Exception) {
                emptyList()
            }
            main.post {
                benchmarking = false
                binding.btnBenchmark.isEnabled = true
                applyResults(results)
            }
        }
    }

    private fun applyResults(results: List<DnsResult>) {
        var best: DnsResult? = null
        for (result in results) {
            val row = rows[result.server.ip] ?: continue
            if (result.available) {
                row.tvAvg.text = ms(result.avg)
                row.tvMin.text = ms(result.min)
                row.tvJitter.text = ms(result.jitter)
            } else {
                row.tvAvg.text = "غير متاح"
                row.tvMin.text = "—"
                row.tvJitter.text = "—"
            }
            row.tvLoss.text = result.lost.toString() + "/" + result.sent
            row.tvServerBadge.visibility = View.GONE
            val current = best
            if (result.available && (current == null || result.avg < current.avg)) best = result
        }

        for (result in results) {
            Log.i(
                TAG,
                "dns " + result.server.name + " " + result.server.ip +
                    " avg=" + String.format(Locale.US, "%.1f", result.avg) +
                    " min=" + String.format(Locale.US, "%.1f", result.min) +
                    " jitter=" + String.format(Locale.US, "%.1f", result.jitter) +
                    " lost=" + result.lost + "/" + result.sent
            )
        }

        val winner = best
        if (winner == null) {
            Log.i(TAG, "dns benchmark: no resolver answered")
            binding.tvBenchmarkStatus.text =
                "مفيش أي سيرفر رد على الاستعلامات من الشبكة دي. التطبيق مش هيعرض أرقام مش حقيقية — جرّب شبكة تانية أو اتأكد إن النت شغال."
            return
        }

        rows[winner.server.ip]?.tvServerBadge?.visibility = View.VISIBLE
        if (!pickedByUser) {
            selected = winner.server
            renderSelection()
        }
        Log.i(TAG, "dns fastest=" + winner.server.name + " avg=" + String.format(Locale.US, "%.1f", winner.avg))
        binding.tvBenchmarkStatus.text = "الأسرع دلوقتي: " + winner.server.name +
            " (" + ms(winner.avg) + " متوسط، " + ms(winner.jitter) + " تذبذب). اضغط على أي سيرفر تختاره انت."
    }

    // -------------------------------------------------------------------- vpn

    private val vpnListener: () -> Unit = { runOnUiThread { renderVpn() } }

    private fun toggleVpn() {
        if (VpnState.running) {
            Log.i(TAG, "stop requested from the screen")
            val stopIntent = Intent(this, DnsVpnService::class.java)
                .setAction(DnsVpnService.ACTION_STOP)
            try {
                startService(stopIntent)
            } catch (e: Exception) {
                Log.w(TAG, "stop intent failed: " + e.message)
            }
            stopService(Intent(this, DnsVpnService::class.java))
            binding.tvVpnStatus.text = "الحالة: بيقف دلوقتي..."
            return
        }
        val request = VpnService.prepare(this)
        if (request != null) vpnPermission.launch(request) else startVpn()
    }

    private fun startVpn() {
        val intent = Intent(this, DnsVpnService::class.java)
            .putExtra(DnsVpnService.EXTRA_DNS, selected.ip)
        ContextCompat.startForegroundService(this, intent)
        binding.tvVpnStatus.text = "الحالة: بيتشغل دلوقتي..."
    }

    private fun renderVpn() {
        val running = VpnState.running
        val key = running.toString() + "|" + VpnState.dnsIp + "|" + VpnState.forwarded.get()
        if (key == lastVpnRender) return
        lastVpnRender = key
        binding.btnVpn.text = if (running) "إيقاف" else "تشغيل"
        binding.tvVpnBadge.text = if (running) "شغال" else "متوقف"
        binding.tvVpnBadge.setTextColor(
            ContextCompat.getColor(this, if (running) R.color.ok else R.color.text_dim)
        )
        binding.tvVpnStatus.text = if (running)
            "الحالة: شغال على DNS " + VpnState.dnsIp
        else
            "الحالة: متوقف"
        binding.tvVpnCount.text = "استعلامات DNS عدّت من الـVPN: " + VpnState.forwarded.get()
    }

    // ------------------------------------------------------------------ games

    private fun refreshGames() {
        val freeFire = isInstalled(PACKAGE_FREE_FIRE)
        val freeFireMax = isInstalled(PACKAGE_FREE_FIRE_MAX)
        binding.btnFreeFire.isEnabled = freeFire
        binding.btnFreeFireMax.isEnabled = freeFireMax
        binding.btnFreeFire.text = if (freeFire) "افتح فري فاير" else "فري فاير — مش متثبتة"
        binding.btnFreeFireMax.text = if (freeFireMax) "افتح فري فاير ماكس" else "فري فاير ماكس — مش متثبتة"
        binding.tvGameStatus.text = when {
            freeFire && freeFireMax -> "النسختين متثبتين على الجهاز."
            freeFire -> "فري فاير متثبتة. فري فاير ماكس مش متثبتة."
            freeFireMax -> "فري فاير ماكس متثبتة. فري فاير مش متثبتة."
            else -> "مفيش فري فاير ولا ماكس متثبتة على الجهاز."
        }
    }

    private fun isInstalled(packageName: String): Boolean = try {
        packageManager.getPackageInfo(packageName, 0)
        true
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    private fun openGame(packageName: String, label: String) {
        val intent = packageManager.getLaunchIntentForPackage(packageName)
        if (intent == null) {
            toast(label + " مش متثبتة على الجهاز.")
            return
        }
        try {
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            toast("مش قادر أفتح " + label + ".")
        }
    }

    // ----------------------------------------------------------------- device

    private fun refreshDevice() {
        val snapshot = try {
            DeviceInfo.read(this)
        } catch (e: Exception) {
            return
        }
        binding.tvStorage.text = DeviceInfo.gb(snapshot.storageUsed) + " من " +
            DeviceInfo.gb(snapshot.storageTotal)
        binding.pbStorage.progress = DeviceInfo.percent(snapshot.storageUsed, snapshot.storageTotal)

        binding.tvRam.text = DeviceInfo.gb(snapshot.ramUsed) + " من " +
            DeviceInfo.gb(snapshot.ramTotal)
        binding.pbRam.progress = DeviceInfo.percent(snapshot.ramUsed, snapshot.ramTotal)

        if (snapshot.batteryPct >= 0) {
            val charging = if (snapshot.charging) " · بتتشحن" else ""
            binding.tvBattery.text = snapshot.batteryPct.toString() + "% · " +
                String.format(Locale.US, "%.0f", snapshot.batteryTempC) + "°م" + charging
            binding.pbBattery.progress = snapshot.batteryPct
        } else {
            binding.tvBattery.text = "غير متاح"
            binding.pbBattery.progress = 0
        }
    }

    private fun openSettings(action: String): Boolean = try {
        startActivity(Intent(action))
        true
    } catch (e: Exception) {
        toast("الإعداد ده مش متاح على الجهاز.")
        false
    }

    private fun dial() {
        try {
            startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + DEVELOPER_PHONE)))
        } catch (e: Exception) {
            toast("مش قادر أفتح لوحة الاتصال.")
        }
    }

    private fun askNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    // ------------------------------------------------------------------ utils

    private fun ms(value: Double): String = String.format(Locale.US, "%.0f ms", value)

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun versionName(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "1.0"
    } catch (e: Exception) {
        "1.0"
    }

    private fun toast(message: String) {
        android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val TAG = "MBNetBoost"
        private const val ROUNDS = 6
        private const val PACKAGE_FREE_FIRE = "com.dts.freefireth"
        private const val PACKAGE_FREE_FIRE_MAX = "com.dts.freefiremax"
        private const val DEVELOPER_PHONE = "01040982528"

        private val TIPS = """
            • جرب شبكة 5GHz بدل 2.4GHz لو الراوتر بيدعمها، الفرق في الاستقرار واضح.
            • اقفل التحميلات وتحديثات التطبيقات في الخلفية قبل ما تلعب.
            • اقعد قريب من الراوتر، أو استخدم كابل/محول شبكة لو الجهاز بيسمح.
            • لو بتلعب على بيانات الموبايل، جرّب مكان تاني في البيت — التغطية بتفرق كتير.
            • إعادة تشغيل الراوتر من وقت للتاني بتفضى الذاكرة بتاعته وبتصلح تعليق الشبكة.
            • قيس من التطبيق ده وشوف استجابة سيرفرات الـDNS، بس افتكر: ده مش بنج اللعبة.
            • بنج اللعبة بيتحدد بالمسافة بينك وبين سيرفر اللعبة وطريق الاتصال، مش بالـDNS.
            • لو البنج عالي في كل حاجة، المشكلة غالبًا في الشبكة نفسها مش في إعدادات الموبايل.
        """.trimIndent()
    }
}
