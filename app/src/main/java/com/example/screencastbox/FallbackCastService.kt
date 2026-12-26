package com.example.screencastbox

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.concurrent.thread

/**
 * Záložný režim bez Shizuku (Android MediaProjection).
 * Na Androide 14+ umožňuje vybrať jednu aplikáciu; po stlačení stredného tlačidla
 * prestane posielať snímky, takže na TV ostane zobrazený posledný obraz aplikácie
 * namiesto tvojej domovskej plochy.
 */
class FallbackCastService : Service() {

    companion object {
        private const val STREAM_MAGIC = 0x53434231
        private const val PORT = 5000
    }

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var encoder: MediaCodec? = null
    private var socket: Socket? = null
    @Volatile private var running = false
    @Volatile private var isContentVisible = true

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startNotif()
        val code = intent?.getIntExtra("code", Activity.RESULT_CANCELED) ?: return START_NOT_STICKY
        val data = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra("data", Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra("data")
        } ?: return START_NOT_STICKY
        val ip = intent.getStringExtra("ip") ?: return START_NOT_STICKY

        val mgr = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projection = mgr.getMediaProjection(code, data).apply {
            registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    stopSelf()
                }

                @SuppressLint("NewApi")
                override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
                    // Keď odídeš na plochu, skryje sa obsah – zadržíme posledný obraz aplikácie na TV
                    isContentVisible = isVisible
                }
            }, null)
        }

        val width = 720
        val height = 1280
        running = true

        thread(name = "FallbackCastThread") {
            try {
                val sock = Socket().apply {
                    tcpNoDelay = true
                    connect(InetSocketAddress(ip, PORT), 5000)
                }
                socket = sock

                val dos = DataOutputStream(sock.getOutputStream())
                dos.writeInt(STREAM_MAGIC)
                dos.writeInt(width)
                dos.writeInt(height)
                dos.flush()

                val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, 3_500_000)
                    setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                }

                val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
                    configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                }
                encoder = codec
                val surface = codec.createInputSurface()

                virtualDisplay = projection?.createVirtualDisplay(
                    "FallbackCast",
                    width,
                    height,
                    resources.displayMetrics.densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    surface,
                    null,
                    null
                )
                codec.start()

                val info = MediaCodec.BufferInfo()
                while (running) {
                    val idx = codec.dequeueOutputBuffer(info, 15_000)
                    if (idx >= 0) {
                        val isCodecConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        if ((isContentVisible || isCodecConfig) && info.size > 0) {
                            val buf = codec.getOutputBuffer(idx)
                            if (buf != null) {
                                val bytes = ByteArray(info.size)
                                buf.position(info.offset)
                                buf.limit(info.offset + info.size)
                                buf.get(bytes)

                                dos.writeInt(info.flags)
                                dos.writeInt(bytes.size)
                                dos.write(bytes)
                                dos.flush()
                            }
                        }
                        codec.releaseOutputBuffer(idx, false)
                    }
                }
            } catch (_: Exception) {
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun startNotif() {
        val chId = "screencastbox_ch"
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(chId, "ScreenCastBox", NotificationManager.IMPORTANCE_LOW)
        )
        val notif = Notification.Builder(this, chId)
            .setContentTitle("ScreenCastBox – prenos na TV aktívny")
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .build()

        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(101, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(101, notif)
        }
    }

    override fun onDestroy() {
        running = false
        runCatching { socket?.close() }
        runCatching { virtualDisplay?.release() }
        runCatching {
            encoder?.stop()
            encoder?.release()
        }
        runCatching { projection?.stop() }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
