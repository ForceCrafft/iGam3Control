package com.igam3.control

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var offlineOverlay: LinearLayout
    private lateinit var offlineTitle: TextView
    private lateinit var offlineSub: TextView
    private lateinit var wolStatus: TextView

    private val mainHandler = Handler(Looper.getMainLooper())
    private var hasLoadError = false
    private var autoRetryCount = 0

    private val prefs by lazy { getSharedPreferences("igam3_prefs", Context.MODE_PRIVATE) }

    private fun getServerUrl(): String =
        prefs.getString("server_url", "http://192.168.11.66:8765")!!.trim().ifEmpty { "http://192.168.11.66:8765" }

    private fun getMacAddress(): String =
        prefs.getString("mac_address", "")!!.trim()

    private fun getBroadcastIp(): String =
        prefs.getString("broadcast_ip", "192.168.11.255")!!.trim().ifEmpty { "192.168.11.255" }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        webView = findViewById(R.id.webView)
        offlineOverlay = findViewById(R.id.offlineOverlay)
        offlineTitle = findViewById(R.id.offlineTitle)
        offlineSub = findViewById(R.id.offlineSub)
        wolStatus = findViewById(R.id.wolStatus)

        webView.setBackgroundColor(Color.parseColor("#0B0E14"))
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            cacheMode = WebSettings.LOAD_NO_CACHE
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            useWideViewPort = true
            loadWithOverviewMode = true
        }

        // BẮT BUỘC: Bật WebChromeClient để hộp thoại confirm() của nút Sleep / Restart / Shutdown hoạt động
        webView.webChromeClient = WebChromeClient()

        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (!hasLoadError && url != null && url.startsWith("http")) {
                    autoRetryCount = 0
                    mainHandler.removeCallbacksAndMessages(null)
                    offlineOverlay.visibility = View.GONE
                    webView.visibility = View.VISIBLE
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame == true) {
                    hasLoadError = true
                    showOfflineScreen("Chạm nút nguồn bên dưới để bật máy (Wake-on-LAN)")
                }
            }
        }

        findViewById<Button>(R.id.btnWol).setOnClickListener { sendWakeOnLan() }
        findViewById<Button>(R.id.btnRetry).setOnClickListener { checkAndLoadPanel() }
        findViewById<Button>(R.id.btnSettingsOffline).setOnClickListener { showSettingsDialog() }
        findViewById<TextView>(R.id.fabSettings).setOnClickListener { showSettingsDialog() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.visibility == View.VISIBLE && webView.canGoBack()) {
                    webView.goBack()
                } else {
                    finish()
                }
            }
        })

        checkAndLoadPanel()
    }

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacksAndMessages(null)
    }

    private fun showOfflineScreen(subMsg: String) {
        webView.visibility = View.INVISIBLE
        offlineOverlay.visibility = View.VISIBLE
        offlineTitle.text = "iGam3 đang tắt"
        offlineSub.text = subMsg
    }

    /** Kiểm tra nhanh kết nối HTTP trước khi nạp WebView để không bao giờ lộ trang lỗi mặc định. */
    private fun checkAndLoadPanel() {
        val urlStr = getServerUrl()
        wolStatus.text = "Đang kiểm tra kết nối..."
        thread {
            var reachable = false
            try {
                val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 1500
                    readTimeout = 1500
                    requestMethod = "GET"
                }
                reachable = (conn.responseCode in 200..399)
                conn.disconnect()
            } catch (_: Exception) {
                reachable = false
            }

            runOnUiThread {
                if (reachable) {
                    hasLoadError = false
                    wolStatus.text = "Đã kết nối iGam3!"
                    webView.loadUrl(urlStr)
                } else {
                    wolStatus.text = "Bật nguồn iGam3"
                    showOfflineScreen("Không thấy iGam3 tại $urlStr")
                }
            }
        }
    }

    private fun scheduleAutoReconnect() {
        if (autoRetryCount >= 12) {
            wolStatus.text = "Bật nguồn iGam3"
            return
        }
        autoRetryCount++
        mainHandler.postDelayed({
            if (offlineOverlay.visibility == View.VISIBLE) {
                wolStatus.text = "Đang chờ iGam3 khởi động... ($autoRetryCount/12)"
                val urlStr = getServerUrl()
                thread {
                    var ok = false
                    try {
                        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                            connectTimeout = 1500
                            readTimeout = 1500
                        }
                        ok = (conn.responseCode in 200..399)
                        conn.disconnect()
                    } catch (_: Exception) {
                        ok = false
                    }
                    runOnUiThread {
                        if (ok) {
                            hasLoadError = false
                            autoRetryCount = 0
                            webView.loadUrl(urlStr)
                        } else {
                            scheduleAutoReconnect()
                        }
                    }
                }
            }
        }, 3000)
    }

    private fun sendWakeOnLan() {
        val mac = getMacAddress()
        if (mac.isEmpty()) {
            Toast.makeText(this, "Hãy nhập địa chỉ MAC của iGam3 trong Cài đặt trước!", Toast.LENGTH_LONG).show()
            showSettingsDialog()
            return
        }
        val bcast = getBroadcastIp()
        wolStatus.text = "Đang gửi tín hiệu bật nguồn..."
        thread {
            try {
                val hex = mac.replace(":", "").replace("-", "").trim()
                require(hex.length == 12) { "Địa chỉ MAC phải gồm 12 ký tự hex (VD: AA:BB:CC:DD:EE:FF)" }
                val macBytes = ByteArray(6) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
                val packetBytes = ByteArray(6 + 16 * 6)
                for (i in 0 until 6) packetBytes[i] = 0xFF.toByte()
                for (i in 0 until 16) {
                    System.arraycopy(macBytes, 0, packetBytes, 6 + i * 6, 6)
                }
                val address = InetAddress.getByName(bcast)
                val packet = DatagramPacket(packetBytes, packetBytes.size, address, 9)
                DatagramSocket().use { socket ->
                    socket.broadcast = true
                    socket.send(packet)
                }
                runOnUiThread {
                    Toast.makeText(this, "Đã gửi WOL tới $mac! Đang chờ máy lên...", Toast.LENGTH_SHORT).show()
                    autoRetryCount = 0
                    mainHandler.removeCallbacksAndMessages(null)
                    wolStatus.text = "Đã gửi tín hiệu! Đang chờ iGam3..."
                    scheduleAutoReconnect()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    wolStatus.text = "Bật nguồn iGam3"
                    Toast.makeText(this, "Lỗi WOL: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun showSettingsDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(52, 32, 52, 16)
        }
        val etUrl = EditText(this).apply {
            hint = "URL iGam3 (VD: http://192.168.11.66:8765)"
            setText(getServerUrl())
        }
        val etMac = EditText(this).apply {
            hint = "Địa chỉ MAC iGam3 (VD: AA:BB:CC:DD:EE:FF)"
            setText(getMacAddress())
        }
        val etBcast = EditText(this).apply {
            hint = "Broadcast IP (VD: 192.168.11.255)"
            setText(getBroadcastIp())
        }
        layout.addView(etUrl)
        layout.addView(etMac)
        layout.addView(etBcast)

        AlertDialog.Builder(this)
            .setTitle("Cài đặt iGam3 Control")
            .setView(layout)
            .setPositiveButton("Lưu & Kết nối") { _, _ ->
                prefs.edit()
                    .putString("server_url", etUrl.text.toString().trim())
                    .putString("mac_address", etMac.text.toString().trim())
                    .putString("broadcast_ip", etBcast.text.toString().trim())
                    .apply()
                checkAndLoadPanel()
            }
            .setNeutralButton("⚡ Gửi WOL") { _, _ ->
                prefs.edit()
                    .putString("mac_address", etMac.text.toString().trim())
                    .putString("broadcast_ip", etBcast.text.toString().trim())
                    .apply()
                sendWakeOnLan()
            }
            .setNegativeButton("Đóng", null)
            .show()
    }
}
