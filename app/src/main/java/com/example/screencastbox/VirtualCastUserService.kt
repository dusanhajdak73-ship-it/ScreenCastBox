package com.example.screencastbox

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Bundle
import androidx.annotation.Keep
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/**
 * Služba bežiaca pod Shizuku (shell oprávnenia bez rootu).
 * Vytvorí nezávislý virtuálny displej, spustí na ňom vybranú aplikáciu
 * a hardvérovo ju kóduje do H.264 streamu priamo do Android TV boxu.
 * Keď používateľ stlačí na mobile stredné tlačidlo (Home), tento displej
 * a aplikácia na ňom ostávajú naživo bežať na televízore.
 */
@Keep
class VirtualCastUserService @Keep constructor(
    private val context: Context
) : IVirtualCast.Stub() {

    companion object {
        private const val STREAM_MAGIC = 0x53434231 // "SCB1"
        private const val PORT = 5000
        private const val FLAG_TRUSTED = 1 shl 10
    }

    private var virtualDisplay: VirtualDisplay? = null
    private var encoder: MediaCodec? = null
    private var socket: Socket? = null
    @Volatile private var active = false
    @Volatile private var currentDisplayId = -1

    override fun startCast(
        ip: String,
        componentName: String,
        width: Int,
        height: Int,
        bitrate: Int
    ) {
        stopCast()
        active = true

        thread(name = "VirtualCastThread") {
            try {
                // 1. Najprv sa pripojíme k Android TV boxu, aby neunikli prvé SPS/PPS rámce
                val sock = Socket().apply {
                    tcpNoDelay = true
                    connect(InetSocketAddress(ip, PORT), 5000)
                }
                socket = sock

                val dos = DataOutputStream(sock.getOutputStream())
                val dis = DataInputStream(sock.getInputStream())

                // Odoslanie hlavičky streamu
                dos.writeInt(STREAM_MAGIC)
                dos.writeInt(width)
                dos.writeInt(height)
                dos.flush()

                // 2. Získanie DisplayManageru pod kontextom shellu
                val shellCtx = runCatching {
                    context.createPackageContext("com.android.shell", 0)
                }.getOrDefault(context)
                val dm = shellCtx.getSystemService(DisplayManager::class.java)

                // 3. Nastavenie hardvérového H.264 kodéra
                val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                    setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                }

                val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
                    configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                }
                encoder = codec

                val inputSurface = codec.createInputSurface()

                // 4. Vytvorenie samostatného virtuálneho displeja
                val baseFlags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                val vd = runCatching {
                    dm.createVirtualDisplay("ScreenCastBoxTV", width, height, 240, inputSurface, baseFlags or FLAG_TRUSTED)
                }.getOrElse {
                    dm.createVirtualDisplay("ScreenCastBoxTV", width, height, 240, inputSurface, baseFlags)
                }
                virtualDisplay = vd
                currentDisplayId = vd.display.displayId

                codec.start()

                // 5. Spustenie vybranej aplikácie výhradne na virtuálnom displeji
                launchAppOnDisplay(currentDisplayId, componentName)

                // 6. Spustenie spätného kanála pre príjem príkazov z ovládača Android TV boxu
                thread(name = "RemoteInputThread") {
                    try {
                        while (active && !sock.isClosed) {
                            val cmdType = dis.readInt()
                            if (cmdType == 1) {
                                val keyCode = dis.readInt()
                                sendKeyEvent(keyCode)
                            }
                        }
                    } catch (_: Exception) {
                        // Koniec spojenia zo strany TV boxu
                    }
                }

                // 7. Slučka odosielania zakódovaných H.264 snímok
                val info = MediaCodec.BufferInfo()
                var lastKeyFrameReq = System.currentTimeMillis()
                while (active) {
                    val idx = codec.dequeueOutputBuffer(info, 15_000)
                    if (idx >= 0) {
                        if (info.size > 0) {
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
                    } else if (System.currentTimeMillis() - lastKeyFrameReq > 3000L) {
                        // Periodické vyžiadanie kľúčovej snímky pre stabilný obraz
                        runCatching {
                            val params = Bundle().apply {
                                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                            }
                            codec.setParameters(params)
                        }
                        lastKeyFrameReq = System.currentTimeMillis()
                    }
                }
            } catch (_: Exception) {
                stopCast()
            }
        }
    }

    private fun launchAppOnDisplay(displayId: Int, componentName: String) {
        if (displayId <= 0) return
        runCatching {
            // FLAG_ACTIVITY_NEW_TASK (0x10000000) | FLAG_ACTIVITY_RESET_TASK_IF_NEEDED (0x00200000)
            Runtime.getRuntime().exec(
                arrayOf(
                    "am", "start",
                    "--display", displayId.toString(),
                    "-a", "android.intent.action.MAIN",
                    "-c", "android.intent.category.LAUNCHER",
                    "-f", "0x10200000",
                    "-n", componentName
                )
            )
        }
    }

    override fun sendKeyEvent(keyCode: Int) {
        val displayId = currentDisplayId
        if (!active || displayId <= 0) return
        runCatching {
            Runtime.getRuntime().exec(
                arrayOf("input", "-d", displayId.toString(), "keyevent", keyCode.toString())
            )
        }
    }

    override fun isRunning(): Boolean = active

    override fun stopCast() {
        active = false
        currentDisplayId = -1
        runCatching { socket?.close() }
        runCatching { virtualDisplay?.release() }
        runCatching {
            encoder?.stop()
            encoder?.release()
        }
        socket = null
        virtualDisplay = null
        encoder = null
    }

    override fun destroy() {
        stopCast()
        exitProcess(0)
    }
}
