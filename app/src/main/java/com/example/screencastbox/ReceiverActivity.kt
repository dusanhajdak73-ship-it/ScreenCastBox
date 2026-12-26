package com.example.screencastbox

import android.graphics.Color
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * Obrazovka prijímača pre Android TV Box.
 * - Vysiela svoju prítomnosť cez UDP (port 5001), aby ju telefón našiel automaticky.
 * - Prijíma H.264 obraz cez TCP (port 5000) a dekóduje ho hardvérovo priamo na TV.
 * - Preposiela stlačenia TV ovládača (šípky, OK, Späť) späť do telefónu.
 */
class ReceiverActivity : AppCompatActivity(), SurfaceHolder.Callback {

    companion object {
        private const val STREAM_MAGIC = 0x53434231
        private const val TCP_PORT = 5000
        private const val UDP_DISCOVERY_PORT = 5001
    }

    private var server: ServerSocket? = null
    private var decoder: MediaCodec? = null
    private var clientOut: DataOutputStream? = null
    private val keyExecutor = Executors.newSingleThreadExecutor()

    private lateinit var rootLayout: FrameLayout
    private lateinit var surfaceView: SurfaceView
    private lateinit var statusText: TextView

    @Volatile private var running = false
    @Volatile private var connected = false
    private var lastBackPressMs = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        surfaceView = SurfaceView(this).apply {
            holder.addCallback(this@ReceiverActivity)
        }

        statusText = TextView(this).apply {
            text = buildWaitingText()
            textSize = 24f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#CC111827"))
            setPadding(44, 32, 44, 32)
            gravity = Gravity.CENTER
        }

        rootLayout = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(surfaceView, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
            addView(statusText, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        }
        setContentView(rootLayout)
    }

    private fun buildWaitingText(): String {
        val ip = getLocalIp()
        return "ScreenCastBox – Prijímač pripravený\n\n" +
            "IP adresa Android boxu: $ip\n" +
            "Otvor aplikáciu v telefóne (box sa nájde automaticky)\n\n" +
            "Tip: Pri prehrávaní môžeš aplikáciu ovládať TV ovládačom.\n" +
            "Dvojitým stlačením SPÄŤ ukončíš prijímač."
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        running = true
        startDiscoveryBeacon()
        startTcpServer(holder)
    }

    /** Vysiela každé 2 sekundy UDP správu v lokálnej sieti, aby telefón nemusel písať IP. */
    private fun startDiscoveryBeacon() {
        thread(name = "UdpBeaconThread") {
            var udp: DatagramSocket? = null
            try {
                udp = DatagramSocket().apply { broadcast = true }
                while (running) {
                    val ip = getLocalIp()
                    if (ip != "Nepripojené k Wi-Fi") {
                        val payload = "SCB_BOX|${Build.MODEL}|$ip|$TCP_PORT".toByteArray(Charsets.UTF_8)
                        val packet = DatagramPacket(
                            payload,
                            payload.size,
                            InetAddress.getByName("255.255.255.255"),
                            UDP_DISCOVERY_PORT
                        )
                        runCatching { udp.send(packet) }
                    }
                    Thread.sleep(2000)
                }
            } catch (_: Exception) {
            } finally {
                runCatching { udp?.close() }
            }
        }
    }

    private fun startTcpServer(holder: SurfaceHolder) {
        thread(name = "TcpReceiverThread") {
            try {
                server = ServerSocket(TCP_PORT)
                while (running) {
                    val client = server!!.accept()
                    connected = true
                    clientOut = DataOutputStream(client.getOutputStream())
                    val dis = DataInputStream(client.getInputStream())

                    try {
                        val magic = dis.readInt()
                        if (magic != STREAM_MAGIC) {
                            client.close()
                            continue
                        }
                        val videoWidth = dis.readInt()
                        val videoHeight = dis.readInt()

                        runOnUiThread {
                            statusText.visibility = View.GONE
                            adjustAspectRatio(videoWidth, videoHeight)
                        }

                        val mediaCodec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
                            val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, videoWidth, videoHeight)
                            configure(fmt, holder.surface, null, 0)
                            start()
                        }
                        decoder = mediaCodec

                        val info = MediaCodec.BufferInfo()
                        while (running) {
                            val flags = dis.readInt()
                            val len = dis.readInt()
                            if (len <= 0 || len > 8_000_000) break

                            val data = ByteArray(len)
                            dis.readFully(data)

                            val inIdx = mediaCodec.dequeueInputBuffer(15_000)
                            if (inIdx >= 0) {
                                mediaCodec.getInputBuffer(inIdx)?.apply {
                                    clear()
                                    put(data)
                                }
                                mediaCodec.queueInputBuffer(
                                    inIdx,
                                    0,
                                    len,
                                    System.nanoTime() / 1000L,
                                    flags
                                )
                            }

                            var outIdx = mediaCodec.dequeueOutputBuffer(info, 0)
                            while (outIdx >= 0) {
                                mediaCodec.releaseOutputBuffer(outIdx, true)
                                outIdx = mediaCodec.dequeueOutputBuffer(info, 0)
                            }
                        }
                    } catch (_: Exception) {
                    } finally {
                        connected = false
                        clientOut = null
                        runCatching {
                            decoder?.stop()
                            decoder?.release()
                        }
                        decoder = null
                        runCatching { client.close() }
                        runOnUiThread {
                            statusText.text = buildWaitingText()
                            statusText.visibility = View.VISIBLE
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    /** Upraví pomer strán SurfaceView podľa prijatého videa, aby nebolo zdeformované. */
    private fun adjustAspectRatio(videoW: Int, videoH: Int) {
        val parentW = rootLayout.width
        val parentH = rootLayout.height
        if (parentW <= 0 || parentH <= 0 || videoW <= 0 || videoH <= 0) return

        val videoRatio = videoW.toFloat() / videoH.toFloat()
        val screenRatio = parentW.toFloat() / parentH.toFloat()

        val targetW: Int
        val targetH: Int
        if (videoRatio > screenRatio) {
            targetW = parentW
            targetH = (parentW / videoRatio).toInt()
        } else {
            targetH = parentH
            targetW = (parentH * videoRatio).toInt()
        }
        surfaceView.layoutParams = FrameLayout.LayoutParams(targetW, targetH, Gravity.CENTER)
    }

    /** Preposiela tlačidlá z ovládača Android boxu späť do aplikácie na virtuálnom displeji. */
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (connected) {
            if (keyCode == KeyEvent.KEYCODE_BACK) {
                val now = System.currentTimeMillis()
                if (now - lastBackPressMs < 900L) {
                    finish()
                    return true
                }
                lastBackPressMs = now
                forwardRemoteKey(KeyEvent.KEYCODE_BACK)
                return true
            }

            val mappedKey = when (keyCode) {
                KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_RIGHT,
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> keyCode
                else -> -1
            }
            if (mappedKey != -1) {
                forwardRemoteKey(mappedKey)
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun forwardRemoteKey(keyCode: Int) {
        val out = clientOut ?: return
        keyExecutor.execute {
            runCatching {
                synchronized(out) {
                    out.writeInt(1)
                    out.writeInt(keyCode)
                    out.flush()
                }
            }
        }
    }

    private fun getLocalIp(): String {
        return runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { !it.isLoopbackAddress && it is Inet4Address }
                ?.hostAddress
        }.getOrNull() ?: "Nepripojené k Wi-Fi"
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        running = false
        connected = false
        runCatching { server?.close() }
        keyExecutor.shutdownNow()
    }
}
