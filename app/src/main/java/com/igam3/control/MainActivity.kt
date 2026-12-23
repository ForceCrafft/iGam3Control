package com.igam3.control

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.view.View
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
import java.net.InetAddress
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var offlineOverlay: LinearLayout
    private lateinit var offlineSub: TextView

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
        offlineSub = findViewById(R.id.offlineSub)

        webView.setBackgroundColor(Color.parseColor("#0B0E14"))
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            cacheMode = WebSettings.LOAD_NO_CACHE
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            useWideViewPort = true
            loadWithOverviewMode = true
        }

        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (url != null && url.startsWith("http")) {
                    offlineOverlay.visibility = View.GONE
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame == true) {
                    offlineSub.text = "Không kết nối được tới ${getServerUrl()}"
                    offlineOverlay.visibility = View.VISIBLE
                }
            }
        }

        findViewById<Button>(R.id.btnWol).setOnClickListener { sendWakeOnLan() }
        findViewById<Button>(R.id.btnRetry).setOnClickListener { loadPanel() }
        findViewById<Button>(R.id.btnSettingsOffline).setOnClickListener { showSettingsDialog() }
        findViewById<TextView>(R.id.fabSettings).setOnClickListener { showSettingsDialog() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) webView.goBack() else finish()
            }
        })

        loadPanel()
    }

    private fun loadPanel() {
        offlineOverlay.visibility = View.GONE
        webView.loadUrl(getServerUrl())
    }

    private fun sendWakeOnLan() {
        val mac = getMacAddress()
        if (mac.isEmpty()) {
            Toast.makeText(this, "Hãy nhập địa chỉ MAC của iGam3 trong Cài đặt trước!", Toast.LENGTH_LONG).show()
            showSettingsDialog()
            return
        }
        val bcast = getBroadcastIp()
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
                    Toast.makeText(this, "Đã gửi tín hiệu bật nguồn tới $mac! Chờ 15–20 giây...", Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                runOnUiThread {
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
            .setPositiveButton("Lưu & Tải lại") { _, _ ->
                prefs.edit()
                    .putString("server_url", etUrl.text.toString().trim())
                    .putString("mac_address", etMac.text.toString().trim())
                    .putString("broadcast_ip", etBcast.text.toString().trim())
                    .apply()
                loadPanel()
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
