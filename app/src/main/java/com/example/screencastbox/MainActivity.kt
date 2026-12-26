package com.example.screencastbox

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.UiModeManager
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import rikka.shizuku.Shizuku
import java.net.DatagramPacket
import java.net.DatagramSocket
import kotlin.concurrent.thread

/**
 * Hlavná aktivita aplikácie ScreenCastBox.
 * - Na Android TV boxe automaticky zvýrazní tlačidlo PRIJÍMAŤ OBRAZ.
 * - Na telefóne automaticky vyhľadá TV box na Wi-Fi, overí Shizuku a ponúkne
 *   výber aplikácie („Čo chceš prenášať na TV?“), ktorá ostane bežať na TV
 *   aj po stlačení stredného tlačidla (Home).
 */
class MainActivity : AppCompatActivity() {

    private lateinit var statusLabel: TextView
    private lateinit var discoveredBoxBtn: Button
    private lateinit var ipInput: EditText
    private lateinit var resToggleBtn: Button

    private var castService: IVirtualCast? = null
    private var openPickerAfterBind = false
    private var useFullHd = false
    @Volatile private var listeningUdp = false
    private var udpSocket: DatagramSocket? = null

    private val prefs by lazy { getSharedPreferences("screencastbox_prefs", MODE_PRIVATE) }

    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(ComponentName(packageName, VirtualCastUserService::class.java.name))
            .daemon(false)
            .processNameSuffix("cast")
            .debuggable(false)
            .version(2)
    }

    private val fallbackCaptureLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            if (res.resultCode == Activity.RESULT_OK && res.data != null) {
                val ip = ipInput.text.toString().trim()
                val intent = Intent(this, FallbackCastService::class.java).apply {
                    putExtra("code", res.resultCode)
                    putExtra("data", res.data)
                    putExtra("ip", ip)
                }
                ContextCompat.startForegroundService(this, intent)
                statusLabel.text = "Stav: Záložný prenos spustený na $ip"
                Toast.makeText(this, "Prenos spustený", Toast.LENGTH_SHORT).show()
            }
        }

    private val shizukuPermListener = Shizuku.OnRequestPermissionResultListener { _, grantResult ->
        if (grantResult == PackageManager.PERMISSION_GRANTED) {
            openPickerAfterBind = true
            Shizuku.bindUserService(userServiceArgs, serviceConn)
        } else {
            Toast.makeText(
                this,
                "Bez povolenia Shizuku nemôže vybraná aplikácia bežať naživo na pozadí",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private val serviceConn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            castService = IVirtualCast.Stub.asInterface(service)
            runOnUiThread {
                statusLabel.text = "Stav: Virtuálny displej (Shizuku) pripravený"
                if (openPickerAfterBind) {
                    openPickerAfterBind = false
                    showAppPickerDialog()
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            castService = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Shizuku.addRequestPermissionResultListener(shizukuPermListener)

        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 10)
        }

        val uiMode = getSystemService(UI_MODE_SERVICE) as UiModeManager
        val isTv = uiMode.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION

        val titleText = TextView(this).apply {
            text = "ScreenCastBox"
            textSize = 26f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 8)
        }

        statusLabel = TextView(this).apply {
            text = if (isTv) {
                "Režim Android TV Box – stlač PRIJÍMAŤ OBRAZ"
            } else {
                "Vyber TV box a zvoľ aplikáciu na zdieľanie"
            }
            textSize = 15f
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(0, 0, 0, 28)
        }

        val btnReceive = createStyledButton(
            label = "PRIJÍMAŤ OBRAZ (Android TV Box)",
            bgHex = "#10B981"
        ) {
            startActivity(Intent(this@MainActivity, ReceiverActivity::class.java))
        }

        discoveredBoxBtn = createStyledButton(
            label = "Hľadám Android box na Wi-Fi...",
            bgHex = "#1E293B"
        ) {
            val foundIp = discoveredBoxBtn.tag as? String
            if (!foundIp.isNullOrEmpty()) {
                ipInput.setText(foundIp)
                prefs.edit().putString("last_ip", foundIp).apply()
                Toast.makeText(this, "Nastavená IP boxu: $foundIp", Toast.LENGTH_SHORT).show()
            }
        }

        ipInput = EditText(this).apply {
            hint = "IP adresa Android boxu (napr. 192.168.1.50)"
            setText(prefs.getString("last_ip", ""))
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#94A3B8"))
            setPadding(32, 28, 32, 28)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1E293B"))
                cornerRadius = 20f
                setStroke(2, Color.parseColor("#475569"))
            }
        }

        resToggleBtn = createStyledButton(
            label = "Rozlíšenie na TV: 720p HD (plynulé)",
            bgHex = "#334155"
        ) {
            useFullHd = !useFullHd
            resToggleBtn.text = if (useFullHd) {
                "Rozlíšenie na TV: 1080p Full HD"
            } else {
                "Rozlíšenie na TV: 720p HD (plynulé)"
            }
        }

        val btnPickApp = createStyledButton(
            label = "VYBRAŤ APPKU A ZDIEĽAŤ NA TV\n(Ostane na TV aj po stlačení stredného tlačidla)",
            bgHex = "#4F46E5"
        ) {
            ensureShizukuAndPickApp()
        }

        val btnFallback = createStyledButton(
            label = "RÝCHLY REŽIM (bez Shizuku)",
            bgHex = "#475569"
        ) {
            startFallbackCapture()
        }

        val btnStop = createStyledButton(
            label = "ZASTAVIŤ ZDIEĽANIE",
            bgHex = "#DC2626"
        ) {
            runCatching { castService?.stopCast() }
            stopService(Intent(this@MainActivity, FallbackCastService::class.java))
            statusLabel.text = "Stav: Zdieľanie zastavené"
            Toast.makeText(this, "Zdieľanie zastavené", Toast.LENGTH_SHORT).show()
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(44, 64, 44, 64)
            addView(titleText)
            addView(statusLabel)
            addView(btnReceive, marginParams())
            if (!isTv) {
                addView(discoveredBoxBtn, marginParams())
                addView(ipInput, marginParams())
                addView(resToggleBtn, marginParams())
                addView(btnPickApp, marginParams())
                addView(btnFallback, marginParams())
                addView(btnStop, marginParams())
            }
        }

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0B0F19"))
            addView(container)
        }
        setContentView(scroll)

        if (isTv) {
            btnReceive.requestFocus()
        } else {
            startUdpDiscoveryListener()
        }
    }

    private fun createStyledButton(label: String, bgHex: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 15f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            isFocusable = true
            setPadding(32, 32, 32, 32)
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadius = 24f
            }
            setOnClickListener { onClick() }
        }
    }

    private fun marginParams(): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            setMargins(0, 0, 0, 24)
        }
    }

    /** Automaticky počúva UDP vysielanie Android TV boxu na porte 5001. */
    private fun startUdpDiscoveryListener() {
        listeningUdp = true
        thread(name = "UdpListenerThread") {
            try {
                val sock = DatagramSocket(5001).apply {
                    broadcast = true
                    reuseAddress = true
                }
                udpSocket = sock
                val buf = ByteArray(512)
                while (listeningUdp) {
                    val pkt = DatagramPacket(buf, buf.size)
                    sock.receive(pkt)
                    val msg = String(pkt.data, 0, pkt.length, Charsets.UTF_8)
                    if (msg.startsWith("SCB_BOX|")) {
                        val parts = msg.split("|")
                        if (parts.size >= 3) {
                            val boxModel = parts[1]
                            val boxIp = parts[2]
                            runOnUiThread {
                                discoveredBoxBtn.tag = boxIp
                                discoveredBoxBtn.text = "Nájdený TV Box: $boxModel ($boxIp) – klikni"
                                (discoveredBoxBtn.background as? GradientDrawable)
                                    ?.setColor(Color.parseColor("#065F46"))
                                if (ipInput.text.isNullOrBlank()) {
                                    ipInput.setText(boxIp)
                                }
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun ensureShizukuAndPickApp() {
        val ip = ipInput.text.toString().trim()
        if (ip.isEmpty()) {
            Toast.makeText(this, "Zadaj IP adresu TV boxu alebo zapni prijímač na TV", Toast.LENGTH_LONG).show()
            return
        }
        prefs.edit().putString("last_ip", ip).apply()

        if (!Shizuku.pingBinder()) {
            AlertDialog.Builder(this)
                .setTitle("Shizuku nie je spustené")
                .setMessage(
                    "Aby vybraná aplikácia ostala bežať naživo na TV aj po stlačení stredného tlačidla, " +
                        "otvor najprv v telefóne aplikáciu Shizuku a klikni v nej na Spustiť."
                )
                .setPositiveButton("Rozumiem", null)
                .show()
            return
        }

        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            Shizuku.requestPermission(100)
            return
        }

        if (castService == null) {
            openPickerAfterBind = true
            Shizuku.bindUserService(userServiceArgs, serviceConn)
            return
        }

        showAppPickerDialog()
    }

    private fun showAppPickerDialog() {
        val pm = packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(intent, 0)
            .filter { it.activityInfo.packageName != packageName }
            .sortedBy { it.loadLabel(pm).toString().lowercase() }

        val labels = apps.map { it.loadLabel(pm).toString() }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("Čo chceš prenášať na TV?")
            .setItems(labels) { _, which ->
                val info = apps[which].activityInfo
                val appLabel = labels[which]
                val ip = ipInput.text.toString().trim()
                val w = if (useFullHd) 1920 else 1280
                val h = if (useFullHd) 1080 else 720
                val bitrate = if (useFullHd) 6_000_000 else 4_000_000

                runCatching {
                    castService?.startCast(ip, "${info.packageName}/${info.name}", w, h, bitrate)
                    statusLabel.text = "Na TV beží: $appLabel – môžeš ísť na plochu mobilu!"
                    Toast.makeText(
                        this,
                        "$appLabel beží na TV. Stlač stredné tlačidlo – mobil máš voľný!",
                        Toast.LENGTH_LONG
                    ).show()
                }.onFailure {
                    Toast.makeText(this, "Chyba spustenia: ${it.message}", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("Zrušiť", null)
            .show()
    }

    private fun startFallbackCapture() {
        val ip = ipInput.text.toString().trim()
        if (ip.isEmpty()) {
            Toast.makeText(this, "Zadaj najprv IP adresu Android boxu", Toast.LENGTH_LONG).show()
            return
        }
        prefs.edit().putString("last_ip", ip).apply()

        val mgr = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val captureIntent = if (Build.VERSION.SDK_INT >= 34) {
            mgr.createScreenCaptureIntent(MediaProjectionConfig.createConfigForUserChoice())
        } else {
            mgr.createScreenCaptureIntent()
        }
        fallbackCaptureLauncher.launch(captureIntent)
    }

    override fun onDestroy() {
        listeningUdp = false
        runCatching { udpSocket?.close() }
        Shizuku.removeRequestPermissionResultListener(shizukuPermListener)
        runCatching { Shizuku.unbindUserService(userServiceArgs, serviceConn, true) }
        super.onDestroy()
    }
}
