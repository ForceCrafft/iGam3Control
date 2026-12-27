package com.igam3.control

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class MainActivity : AppCompatActivity() {

    companion object {
        private const val PREFS_NAME = "igam3_control_prefs"
        private const val KEY_IP = "last_ip"
        private const val KEY_MAC = "wol_mac"
        private const val KEY_BROADCAST = "wol_broadcast"
        private const val KEY_HOSTNAME = "hostname"
        private const val KEY_IS_WIFI = "is_wifi"
        private const val DEFAULT_IP = "192.168.11.66"
        private const val TARGET_PORT = 8765
        private const val HEARTBEAT_MS = 3500L
        private const val MAX_FAIL_BEFORE_OFFLINE = 2
    }

    private lateinit var webView: WebView
    private lateinit var offlineOverlay: ScrollView
    private lateinit var tvOfflineTitle: TextView
    private lateinit var tvOfflineStatus: TextView
    private lateinit var tvSavedInfo: TextView
    private lateinit var tvWifiHint: TextView
    private lateinit var btnWakeWol: FrameLayout

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val isScanning = AtomicBoolean(false)
    private val isWaking = AtomicBoolean(false)
    private var heartbeatRunning = false
    private var failCount = 0
    private var loadedIp: String? = null

    private val prefs by lazy { getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }

    private val heartbeatRunnable = object : Runnable {
        override fun run() {
            if (!heartbeatRunning) return
            ioExecutor.execute {
                val ip = currentIp()
                val info = probeHost(ip, 1500, 1800)
                if (info != null) {
                    saveNetworkInfo(info)
                    failCount = 0
                    mainHandler.post {
                        refreshSavedInfoUI()
                        if (offlineOverlay.visibility == View.VISIBLE && !isWaking.get()) {
                            loadWebUi(info.ip, forceReload = true)
                        }
                    }
                } else {
                    failCount++
                    if (failCount >= MAX_FAIL_BEFORE_OFFLINE && offlineOverlay.visibility != View.VISIBLE) {
                        // Thử quét lại LAN trước khi chuyển hẳn sang màn hình đánh thức (phòng DHCP đổi IP)
                        mainHandler.post {
                            showOfflineScreen(
                                "iGam3 không phản hồi",
                                "Không liên lạc được với $ip:$TARGET_PORT. Đang tự dò IP mới..."
                            )
                        }
                        discoverOnLan(autoLoad = true, userInitiated = false)
                    }
                }
            }
            mainHandler.postDelayed(this, HEARTBEAT_MS)
        }
    }

    data class NetInfo(
        val ip: String,
        val mac: String,
        val broadcast: String,
        val hostname: String,
        val isWifi: Boolean
    )

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        webView = findViewById(R.id.webView)
        offlineOverlay = findViewById(R.id.offlineOverlay)
        tvOfflineTitle = findViewById(R.id.tvOfflineTitle)
        tvOfflineStatus = findViewById(R.id.tvOfflineStatus)
        tvSavedInfo = findViewById(R.id.tvSavedInfo)
        tvWifiHint = findViewById(R.id.tvWifiHint)
        btnWakeWol = findViewById(R.id.btnWakeWol)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            cacheMode = WebSettings.LOAD_DEFAULT
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            userAgentString = "$userAgentString iGam3ControlApp/3.8.0"
        }
        webView.addJavascriptInterface(AndroidBridge(), "AndroidBridge")
        // Bắt buộc có WebChromeClient để JS confirm() / alert() không bị tự động trả false
        webView.webChromeClient = object : WebChromeClient() {
            override fun onJsConfirm(
                view: WebView?,
                url: String?,
                message: String?,
                result: JsResult?
            ): Boolean {
                if (isFinishing || isDestroyed) {
                    result?.cancel()
                    return true
                }
                var handled = false
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("Xác nhận")
                    .setMessage(message ?: "")
                    .setPositiveButton("Đồng ý") { _, _ ->
                        if (!handled) {
                            handled = true
                            result?.confirm()
                        }
                    }
                    .setNegativeButton("Hủy") { _, _ ->
                        if (!handled) {
                            handled = true
                            result?.cancel()
                        }
                    }
                    .setOnCancelListener {
                        if (!handled) {
                            handled = true
                            result?.cancel()
                        }
                    }
                    .setOnDismissListener {
                        if (!handled) {
                            handled = true
                            result?.cancel()
                        }
                    }
                    .show()
                return true
            }

            override fun onJsAlert(
                view: WebView?,
                url: String?,
                message: String?,
                result: JsResult?
            ): Boolean {
                if (isFinishing || isDestroyed) {
                    result?.confirm()
                    return true
                }
                var handled = false
                AlertDialog.Builder(this@MainActivity)
                    .setMessage(message ?: "")
                    .setPositiveButton("Đóng") { _, _ ->
                        if (!handled) {
                            handled = true
                            result?.confirm()
                        }
                    }
                    .setOnCancelListener {
                        if (!handled) {
                            handled = true
                            result?.confirm()
                        }
                    }
                    .setOnDismissListener {
                        if (!handled) {
                            handled = true
                            result?.confirm()
                        }
                    }
                    .show()
                return true
            }
        }
        webView.webViewClient = object : WebViewClient() {
            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame == true) {
                    showOfflineScreen(
                        "iGam3 không phản hồi",
                        "Không mở được Web UI cổng $TARGET_PORT. Đang tự dò IP..."
                    )
                    discoverOnLan(autoLoad = true, userInitiated = false)
                }
            }
        }

        btnWakeWol.setOnClickListener { triggerWakeOnLan() }
        findViewById<Button>(R.id.btnRescan).setOnClickListener {
            discoverOnLan(autoLoad = true, userInitiated = true)
        }
        findViewById<Button>(R.id.btnCopyMac).setOnClickListener { copyMacToClipboard() }
        findViewById<Button>(R.id.btnWolSettings).setOnClickListener { showWolSettingsDialog() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (offlineOverlay.visibility != View.VISIBLE && webView.canGoBack()) {
                    webView.goBack()
                } else {
                    finish()
                }
            }
        })

        refreshSavedInfoUI()
        showOfflineScreen("Đang kết nối iGam3...", "Tự dò IP & MAC tại cổng $TARGET_PORT")
        handleIncomingIntent(intent)
        discoverOnLan(autoLoad = true, userInitiated = false)
    }

    // Lưu ý: nếu build bằng compileSdk <= 34 (androidx.activity cũ), đổi `intent: Intent` thành `intent: Intent?`
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        val data: Uri = intent?.data ?: return
        if (data.scheme == "igam3control" && data.host == "wake") {
            showOfflineScreen("Đánh thức iGam3", "Đang chuẩn bị gửi gói Wake-on-LAN...")
            triggerWakeOnLan()
        }
    }

    override fun onResume() {
        super.onResume()
        heartbeatRunning = true
        mainHandler.removeCallbacks(heartbeatRunnable)
        mainHandler.postDelayed(heartbeatRunnable, 1500L)
    }

    override fun onPause() {
        heartbeatRunning = false
        mainHandler.removeCallbacks(heartbeatRunnable)
        super.onPause()
    }

    override fun onDestroy() {
        heartbeatRunning = false
        mainHandler.removeCallbacks(heartbeatRunnable)
        ioExecutor.shutdownNow()
        webView.destroy()
        super.onDestroy()
    }

    private fun currentIp(): String = prefs.getString(KEY_IP, DEFAULT_IP)?.ifBlank { DEFAULT_IP } ?: DEFAULT_IP
    private fun currentMac(): String = prefs.getString(KEY_MAC, "") ?: ""
    private fun currentBroadcast(): String = prefs.getString(KEY_BROADCAST, "") ?: ""

    private fun normalizeMac(raw: String): String {
        val clean = raw.replace(Regex("[^0-9a-fA-F]"), "")
        if (clean.length != 12) return ""
        return clean.chunked(2).joinToString(":").uppercase()
    }

    private fun saveNetworkInfo(info: NetInfo) {
        val editor = prefs.edit()
        if (info.ip.isNotBlank()) editor.putString(KEY_IP, info.ip)
        val normMac = normalizeMac(info.mac)
        if (normMac.isNotBlank()) editor.putString(KEY_MAC, normMac)
        if (info.broadcast.isNotBlank()) editor.putString(KEY_BROADCAST, info.broadcast)
        if (info.hostname.isNotBlank()) editor.putString(KEY_HOSTNAME, info.hostname)
        editor.putBoolean(KEY_IS_WIFI, info.isWifi)
        editor.apply()
    }

    private fun refreshSavedInfoUI() {
        val ip = currentIp()
        val mac = currentMac().ifBlank { "Chưa có (tự lấy khi kết nối)" }
        val bcast = currentBroadcast().ifBlank { inferPhoneBroadcast() }
        val isWifi = prefs.getBoolean(KEY_IS_WIFI, false)
        tvSavedInfo.text = "IP iGam3:  $ip:$TARGET_PORT\nMAC WoL:   $mac\nBroadcast: $bcast"
        tvWifiHint.visibility = if (isWifi) View.VISIBLE else View.GONE
    }

    private fun showOfflineScreen(title: String, status: String) {
        refreshSavedInfoUI()
        tvOfflineTitle.text = title
        tvOfflineStatus.text = status
        offlineOverlay.visibility = View.VISIBLE
        webView.visibility = View.INVISIBLE
        webView.stopLoading()
    }

    private fun loadWebUi(ip: String, forceReload: Boolean = false) {
        val targetUrl = "http://$ip:$TARGET_PORT/"
        offlineOverlay.visibility = View.GONE
        webView.visibility = View.VISIBLE
        if (forceReload || loadedIp != ip || webView.url.isNullOrBlank() || !webView.url!!.startsWith(targetUrl)) {
            loadedIp = ip
            webView.loadUrl(targetUrl)
        }
    }

    private fun copyMacToClipboard() {
        val mac = currentMac()
        if (mac.isBlank()) {
            Toast.makeText(this, "Chưa lưu được địa chỉ MAC từ iGam3", Toast.LENGTH_SHORT).show()
            return
        }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("iGam3 MAC", mac))
        Toast.makeText(this, "Đã chép MAC: $mac", Toast.LENGTH_SHORT).show()
    }

    private fun probeHost(ip: String, connectMs: Int, readMs: Int): NetInfo? {
        // 1. Ưu tiên /api/discover (v3.7.4+ trả thẳng IP, MAC, Broadcast)
        try {
            val conn = (URL("http://$ip:$TARGET_PORT/api/discover").openConnection() as HttpURLConnection).apply {
                connectTimeout = connectMs
                readTimeout = readMs
                requestMethod = "GET"
                setRequestProperty("X-iGam3-Scan", "1")
            }
            if (conn.responseCode == 200) {
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val j = JSONObject(body)
                if (j.optString("app") == "igam3_control") {
                    return NetInfo(
                        ip = j.optString("ip", ip).ifBlank { ip },
                        mac = j.optString("mac", ""),
                        broadcast = j.optString("broadcast", ""),
                        hostname = j.optString("hostname", "iGam3"),
                        isWifi = j.optBoolean("is_wifi", false)
                    )
                }
            }
            conn.disconnect()
        } catch (_: Exception) {
        }

        // 2. Fallback /api/state cho bản cũ v3.7.2 / v3.7.3 chưa có /api/discover
        try {
            val conn = (URL("http://$ip:$TARGET_PORT/api/state").openConnection() as HttpURLConnection).apply {
                connectTimeout = connectMs
                readTimeout = readMs
                requestMethod = "GET"
                setRequestProperty("X-iGam3-Scan", "1")
            }
            if (conn.responseCode == 200) {
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val j = JSONObject(body)
                if (j.has("roon_connected") && j.has("running_apps")) {
                    val net = j.optJSONObject("network")
                    return NetInfo(
                        ip = net?.optString("ip", ip)?.ifBlank { ip } ?: ip,
                        mac = net?.optString("mac", "") ?: "",
                        broadcast = net?.optString("broadcast", "") ?: "",
                        hostname = net?.optString("hostname", "iGam3") ?: "iGam3",
                        isWifi = net?.optBoolean("is_wifi", false) ?: false
                    )
                }
            }
            conn.disconnect()
        } catch (_: Exception) {
        }
        return null
    }

    private fun getPhoneLanPrefix(): String {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val ni = interfaces.nextElement()
                val name = ni.name.lowercase()
                if (!ni.isUp || ni.isLoopback || name.startsWith("rmnet") || name.startsWith("tun") || name.startsWith("wg")) {
                    continue
                }
                val addrs = ni.inetAddresses
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    if (a is Inet4Address && !a.isLoopbackAddress && !a.isLinkLocalAddress) {
                        val ip = a.hostAddress ?: continue
                        val parts = ip.split(".")
                        if (parts.size == 4) return "${parts[0]}.${parts[1]}.${parts[2]}."
                    }
                }
            }
        } catch (_: Exception) {
        }
        val savedParts = currentIp().split(".")
        return if (savedParts.size == 4) "${savedParts[0]}.${savedParts[1]}.${savedParts[2]}." else "192.168.11."
    }

    private fun inferPhoneBroadcast(): String = "${getPhoneLanPrefix()}255"

    private fun scanSubnetForIGam3(): NetInfo? {
        val prefix = getPhoneLanPrefix()
        val found = AtomicReference<NetInfo?>(null)
        val pool = Executors.newFixedThreadPool(32)
        for (i in 1..254) {
            val candidate = "$prefix$i"
            pool.execute {
                if (found.get() != null) return@execute
                var open = false
                try {
                    Socket().use { s ->
                        s.connect(InetSocketAddress(candidate, TARGET_PORT), 220)
                        open = true
                    }
                } catch (_: Exception) {
                }
                if (open && found.get() == null) {
                    val info = probeHost(candidate, 900, 1200)
                    if (info != null) {
                        found.compareAndSet(null, info)
                    }
                }
            }
        }
        pool.shutdown()
        try {
            pool.awaitTermination(5, TimeUnit.SECONDS)
        } catch (_: Exception) {
            pool.shutdownNow()
        }
        return found.get()
    }

    private fun discoverOnLan(autoLoad: Boolean, userInitiated: Boolean) {
        if (!isScanning.compareAndSet(false, true)) return
        if (userInitiated) {
            mainHandler.post {
                tvOfflineStatus.text = "Đang quét dải LAN tìm cổng $TARGET_PORT..."
            }
        }
        ioExecutor.execute {
            try {
                // Thử nhanh IP đã lưu trước
                var info = probeHost(currentIp(), 700, 900)
                if (info == null) {
                    info = scanSubnetForIGam3()
                }
                if (info != null) {
                    saveNetworkInfo(info)
                    failCount = 0
                    mainHandler.post {
                        refreshSavedInfoUI()
                        if (autoLoad) loadWebUi(info.ip, forceReload = true)
                        if (userInitiated) {
                            Toast.makeText(
                                this,
                                "Đã tìm thấy ${info.hostname}: ${info.ip} (${info.mac.ifBlank { "chưa có MAC" }})",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                } else {
                    mainHandler.post {
                        showOfflineScreen(
                            "iGam3 đang ngủ / tắt nguồn",
                            "Không tìm thấy thiết bị mở cổng $TARGET_PORT trong mạng LAN. Bấm nút nguồn để đánh thức."
                        )
                        if (userInitiated) {
                            Toast.makeText(this, "Không tìm thấy iGam3 tại cổng $TARGET_PORT", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            } finally {
                isScanning.set(false)
            }
        }
    }

    private fun triggerWakeOnLan() {
        val mac = normalizeMac(currentMac())
        if (mac.isBlank()) {
            Toast.makeText(this, "Chưa có địa chỉ MAC! Hãy kết nối iGam3 1 lần để tự lấy hoặc nhập trong Cài đặt.", Toast.LENGTH_LONG).show()
            showWolSettingsDialog()
            return
        }
        if (!isWaking.compareAndSet(false, true)) return
        mainHandler.post {
            showOfflineScreen("Đang đánh thức iGam3...", "Đang gửi gói Magic Packet tới $mac")
        }

        ioExecutor.execute {
            try {
                val targets = linkedSetOf(
                    currentBroadcast(),
                    inferPhoneBroadcast(),
                    "255.255.255.255"
                ).filter { it.isNotBlank() }

                sendMagicPacket(mac, targets)

                val startMs = System.currentTimeMillis()
                var awakeInfo: NetInfo? = null
                var attempt = 0
                while (System.currentTimeMillis() - startMs < 45000L && !Thread.currentThread().isInterrupted) {
                    attempt++
                    val elapsed = ((System.currentTimeMillis() - startMs) / 1000L).toInt()
                    mainHandler.post {
                        tvOfflineStatus.text = "Đã gửi WoL tới $mac — chờ iGam3 phản hồi... (${elapsed}s)"
                    }
                    awakeInfo = probeHost(currentIp(), 700, 900)
                    if (awakeInfo == null && (attempt == 7 || attempt == 16)) {
                        awakeInfo = scanSubnetForIGam3()
                    }
                    if (awakeInfo != null) break
                    Thread.sleep(1500L)
                }

                if (awakeInfo != null) {
                    saveNetworkInfo(awakeInfo)
                    failCount = 0
                    mainHandler.post {
                        Toast.makeText(this, "iGam3 đã thức dậy (${awakeInfo.ip})!", Toast.LENGTH_SHORT).show()
                        loadWebUi(awakeInfo.ip, forceReload = true)
                    }
                } else {
                    mainHandler.post {
                        tvOfflineTitle.text = "Chưa thấy iGam3 phản hồi"
                        tvOfflineStatus.text = "Đã gửi WoL tới $mac nhưng chưa thấy mở cổng $TARGET_PORT. Hãy kiểm tra dây LAN & BIOS WoL."
                    }
                }
            } catch (e: Exception) {
                mainHandler.post {
                    tvOfflineStatus.text = "Lỗi gửi WoL: ${e.message}"
                }
            } finally {
                isWaking.set(false)
            }
        }
    }

    private fun sendMagicPacket(macStr: String, broadcastIps: List<String>) {
        val hexParts = macStr.split(":")
        val macBytes = ByteArray(6) { hexParts[it].toInt(16).toByte() }
        val packetBytes = ByteArray(6 + 16 * 6)
        for (i in 0 until 6) packetBytes[i] = 0xFF.toByte()
        for (i in 0 until 16) {
            System.arraycopy(macBytes, 0, packetBytes, 6 + i * 6, 6)
        }
        DatagramSocket().use { socket ->
            socket.broadcast = true
            val ports = intArrayOf(9, 7)
            repeat(3) {
                for (ipStr in broadcastIps) {
                    try {
                        val addr = InetAddress.getByName(ipStr)
                        for (p in ports) {
                            socket.send(DatagramPacket(packetBytes, packetBytes.size, addr, p))
                        }
                    } catch (_: Exception) {
                    }
                }
                Thread.sleep(250L)
            }
        }
    }

    private fun showWolSettingsDialog() {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        val etIp = EditText(this).apply {
            hint = "IP iGam3 (VD: 192.168.11.66)"
            setText(currentIp())
        }
        val etMac = EditText(this).apply {
            hint = "Địa chỉ MAC (VD: AA:BB:CC:DD:EE:FF)"
            setText(currentMac())
            inputType = InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
        }
        val etBcast = EditText(this).apply {
            hint = "Broadcast IP (VD: 192.168.11.255)"
            setText(currentBroadcast().ifBlank { inferPhoneBroadcast() })
        }
        val btnPaste = Button(this).apply {
            text = "Dán MAC từ khay nhớ tạm"
            isAllCaps = false
            setOnClickListener {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clipTxt = cm.primaryClip?.getItemAt(0)?.coerceToText(this@MainActivity)?.toString().orEmpty()
                val norm = normalizeMac(clipTxt)
                if (norm.isNotBlank()) {
                    etMac.setText(norm)
                    Toast.makeText(this@MainActivity, "Đã dán MAC: $norm", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this@MainActivity, "Clipboard chưa có địa chỉ MAC hợp lệ", Toast.LENGTH_SHORT).show()
                }
            }
        }
        container.addView(etIp)
        container.addView(etMac)
        container.addView(etBcast)
        container.addView(btnPaste)

        AlertDialog.Builder(this)
            .setTitle("Cấu hình Kết nối & Wake-on-LAN")
            .setView(container)
            .setPositiveButton("Lưu") { _, _ ->
                val newIp = etIp.text.toString().trim().ifBlank { DEFAULT_IP }
                val rawMac = etMac.text.toString().trim()
                val normMac = if (rawMac.isBlank()) "" else normalizeMac(rawMac)
                val newBcast = etBcast.text.toString().trim().ifBlank { inferPhoneBroadcast() }
                if (rawMac.isNotBlank() && normMac.isBlank()) {
                    Toast.makeText(this, "Định dạng MAC chưa đúng (cần 12 ký tự hex)", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                prefs.edit()
                    .putString(KEY_IP, newIp)
                    .putString(KEY_MAC, normMac)
                    .putString(KEY_BROADCAST, newBcast)
                    .apply()
                refreshSavedInfoUI()
                discoverOnLan(autoLoad = true, userInitiated = true)
            }
            .setNeutralButton("Quét tự động") { _, _ ->
                discoverOnLan(autoLoad = true, userInitiated = true)
            }
            .setNegativeButton("Đóng", null)
            .show()
    }

    inner class AndroidBridge {
        @JavascriptInterface
        fun onNetworkInfo(jsonStr: String) {
            try {
                val j = JSONObject(jsonStr)
                saveNetworkInfo(
                    NetInfo(
                        ip = j.optString("ip", currentIp()),
                        mac = j.optString("mac", ""),
                        broadcast = j.optString("broadcast", ""),
                        hostname = j.optString("hostname", "iGam3"),
                        isWifi = j.optBoolean("is_wifi", false)
                    )
                )
                mainHandler.post { refreshSavedInfoUI() }
            } catch (_: Exception) {
            }
        }

        @JavascriptInterface
        fun onPowerAction(action: String) {
            mainHandler.post {
                val title = when (action) {
                    "sleep" -> "iGam3 đang vào chế độ Ngủ"
                    "shutdown" -> "iGam3 đang tắt nguồn"
                    "restart" -> "iGam3 đang khởi động lại..."
                    else -> "iGam3 đang ngoại tuyến"
                }
                failCount = MAX_FAIL_BEFORE_OFFLINE
                showOfflineScreen(title, "Bấm nút nguồn bên dưới để đánh thức qua Wake-on-LAN.")
            }
        }

        @JavascriptInterface
        fun requestWake() {
            mainHandler.post { triggerWakeOnLan() }
        }

        @JavascriptInterface
        fun requestRescan() {
            mainHandler.post { discoverOnLan(autoLoad = true, userInitiated = true) }
        }
    }
}
