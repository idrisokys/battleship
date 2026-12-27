package com.hue.tv

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import kotlin.random.Random
import android.widget.*
import java.util.UUID
import kotlin.math.pow

@SuppressLint("MissingPermission")
class MainActivity : Activity() {
    companion object {
        val SVC: UUID = UUID.fromString("932c32bd-0000-47a2-835a-a8d455b859dd")
        fun ch(n: Int): UUID = UUID.fromString("932c32bd-000$n-47a2-835a-a8d455b859dd")
        val POWER = ch(2); val BRI = ch(3); val TEMP = ch(4); val COLOR = ch(5)
    }

    private lateinit var prefs: android.content.SharedPreferences
    private lateinit var root: LinearLayout
    private lateinit var status: TextView
    private var gatt: BluetoothGatt? = null
    private val chars = HashMap<UUID, BluetoothGattCharacteristic>()
    private val queue = ArrayDeque<Pair<UUID, ByteArray>>()
    private var busy = false
    private var failCount = 0
    private var lastWriteAt = 0L
    private var isOn = false      // lambaya güç komutu gönderildi mi
    private var sentBri = -1      // lambaya son gönderilen parlaklık
    private var lastLabel = ""
    private var readWait: MutableSet<UUID>? = null     // henüz okunmamış özellikler
    private val readVals = HashMap<UUID, ByteArray?>()
    private var stateCb: ((Map<UUID, ByteArray?>) -> Unit)? = null
    private val gapMs = 150L      // iki yazma arası minimum süre (renk hızı sınırı)
    private var bri = 254
    private var scanning = false
    private val seen = HashSet<String>()

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        prefs = getSharedPreferences("hue", MODE_PRIVATE)
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#111111")); setPadding(24, 16, 24, 24)
        }
        // Üst satır sabit: liste kaydırılsa da renk adı görünür
        status = text("", 22f).apply { gravity = android.view.Gravity.CENTER; setPadding(24, 32, 24, 24) }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#111111"))
            addView(status, LinearLayout.LayoutParams(-1, -2))
            addView(ScrollView(this@MainActivity).apply { addView(root) })
        })
        val need = if (Build.VERSION.SDK_INT >= 31)
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        if (need.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) start()
        else requestPermissions(need, 1)
    }

    override fun onRequestPermissionsResult(c: Int, p: Array<out String>, r: IntArray) {
        if (r.isNotEmpty() && r.all { it == PackageManager.PERMISSION_GRANTED }) start()
        else { root.removeAllViews(); root.addView(text("Bluetooth izni gerekli. Uygulamayı yeniden açıp izin verin.", 24f)) }
    }

    private fun adapter(): BluetoothAdapter? = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter

    private fun start() {
        val saved = prefs.getString("addr", null)
        if (saved != null && adapter()?.isEnabled == true) connect(saved) else showScan()
    }

    // Bluetooth / konum kapalıysa sorar; hazırsa true döner
    private fun ready(): Boolean {
        val a = adapter()
        if (a == null) {
            root.removeAllViews(); root.addView(text("Bu telefonda Bluetooth yok.", 24f)); return false
        }
        if (!a.isEnabled) {
            ask("Bluetooth kapalı. Açılsın mı?", Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)); return false
        }
        // Android 10-11'de tarama için konum da açık olmalı
        if (Build.VERSION.SDK_INT <= 30 && !(getSystemService(LOCATION_SERVICE) as LocationManager).isLocationEnabled) {
            ask("Lambayı aramak için konum gerekli. Konum ayarı açılsın mı?", Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)); return false
        }
        return true
    }

    private fun ask(msg: String, intent: Intent) {
        val open = { startActivityForResult(intent, 2) }
        root.removeAllViews(); status.text = ""
        root.addView(text(msg, 22f))
        root.addView(button("Aç", Color.parseColor("#1E88E5"), w = -1) { open() })   // "Hayır" denirse tekrar açabilmek için
        AlertDialog.Builder(this).setMessage(msg)
            .setPositiveButton("Aç") { _, _ -> open() }
            .setNegativeButton("Hayır", null)
            .show()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == 2) start()
    }

    // ---------- UI helpers ----------
    private fun text(t: String, size: Float) = TextView(this).apply {
        text = t; textSize = size; setTextColor(Color.WHITE); setPadding(0, 8, 0, 8)
    }

    private fun button(label: String, bg: Int, fg: Int = Color.WHITE, w: Int = 150, h: Int = 90, onClick: () -> Unit) =
        Button(this).apply {
            text = label; setTextColor(fg); isFocusable = true
            minWidth = 0; minHeight = 0; minimumWidth = 0; minimumHeight = 0; setPadding(0, 0, 0, 0)
            val d = GradientDrawable().apply { setColor(bg); cornerRadius = 16f }
            val f = GradientDrawable().apply { setColor(bg); cornerRadius = 16f; setStroke(8, Color.WHITE) }
            background = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), f); addState(intArrayOf(), d)
            }
            layoutParams = LinearLayout.LayoutParams(w, h).apply { setMargins(8, 8, 8, 8) }
            setOnClickListener { onClick() }
        }

    private fun ui(msg: String) = runOnUiThread { status.text = msg }

    // ---------- Scan ----------
    private val scanCb = object : ScanCallback() {
        override fun onScanResult(type: Int, r: ScanResult) {
            val name = r.scanRecord?.deviceName ?: r.device.name ?: return
            if (!seen.add(r.device.address)) return
            val hue = name.contains("hue", true)
            runOnUiThread {
                val b = button((if (hue) "★ " else "") + name + "  (" + r.device.address + ")",
                    if (hue) Color.parseColor("#1E88E5") else Color.parseColor("#37474F"), w = -1) {
                    stopScan(); connect(r.device.address)
                }
                // cihazlar arasında bir satır boşluk
                (b.layoutParams as LinearLayout.LayoutParams).bottomMargin = (24 * resources.displayMetrics.density).toInt()
                root.addView(b, if (hue) 2 else root.childCount)
            }
        }
    }

    private fun stopScan() {
        if (scanning) { adapter()?.bluetoothLeScanner?.stopScan(scanCb); scanning = false }
    }

    private fun showScan() {
        stopScan(); seen.clear()
        if (!ready()) return
        root.removeAllViews()
        root.addView(text("Hue ışığını seç", 32f))
        root.addView(text("Işığın pairing modunda olması gerekir (fabrika reseti / Hue uygulamasından silinmiş). ★ işaretliler Hue.", 18f))
        status.text = "Taranıyor..."
        adapter()?.bluetoothLeScanner?.startScan(scanCb); scanning = true
    }

    // ---------- Connect ----------
    private var bondRx: android.content.BroadcastReceiver? = null

    private fun unregisterBond() {
        bondRx?.let { try { unregisterReceiver(it) } catch (_: Exception) {} }
        bondRx = null
    }

    private fun connect(addr: String) {
        root.removeAllViews(); root.addView(text("Bağlanılıyor...", 28f))
        chars.clear(); resetWriteState()
        gatt?.close(); gatt = null
        unregisterBond()
        val dev = adapter()!!.getRemoteDevice(addr)
        if (dev.bondState == BluetoothDevice.BOND_BONDED) { openGatt(dev); return }
        ui("Eşleşiliyor... Telefonda onay çıkarsa kabul edin.")
        var sawBonding = false
        val rx = object : android.content.BroadcastReceiver() {
            @Suppress("DEPRECATION")
            override fun onReceive(c: android.content.Context, i: android.content.Intent) {
                val d = i.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                if (d?.address != addr) return
                when (i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1)) {
                    BluetoothDevice.BOND_BONDING -> sawBonding = true
                    BluetoothDevice.BOND_BONDED -> { unregisterBond(); openGatt(dev) }
                    BluetoothDevice.BOND_NONE -> if (sawBonding) { unregisterBond(); ui("Eşleşme olmadı, eşleşmesiz deneniyor..."); openGatt(dev) }
                }
            }
        }
        bondRx = rx
        registerReceiver(rx, android.content.IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED))
        if (!dev.createBond()) { unregisterBond(); openGatt(dev) }
        handler.postDelayed({ if (bondRx != null) { unregisterBond(); ui("Eşleşme zaman aşımı, deneniyor..."); openGatt(dev) } }, 20000)
    }

    private fun openGatt(dev: BluetoothDevice) {
        if (gatt != null) return
        gatt = dev.connectGatt(this, false, gattCb, BluetoothDevice.TRANSPORT_LE)
    }

    private val gattCb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, st: Int, ns: Int) {
            if (ns == BluetoothProfile.STATE_CONNECTED) {
                ui("Bağlandı, servisler aranıyor...")
                handler.postDelayed({ g.discoverServices() }, 600)
            } else runOnUiThread {
                g.close(); gatt = null; resetWriteState(); prefs.edit().remove("addr").apply()
                showScan(); status.text = "Bağlantı kesildi (kod $st). Tekrar seçin."
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, st: Int) {
            val s = g.getService(SVC)
            if (s == null) {
                val list = g.services.joinToString("\n") { it.uuid.toString().take(8) }
                runOnUiThread { prefs.edit().remove("addr").apply(); showScan(); status.text = "Hue servisi yok. Bulunan servisler:\n$list" }
                return
            }
            for (id in listOf(POWER, BRI, COLOR, TEMP)) s.getCharacteristic(id)?.let { chars[id] = it }
            prefs.edit().putString("addr", g.device.address).apply()
            runOnUiThread { showPicker(); status.text = "Bağlı"
                // Ses tuşları lambanın mevcut parlaklığından devam etsin
                readState { m -> m[BRI]?.firstOrNull()?.let { bri = (it.toInt() and 0xFF).coerceIn(1, 254) } }
            }
        }

        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, st: Int) { onReadDone(c, c.value, st) }

        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, st: Int) { onReadDone(c, value, st) }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, st: Int) {
            handler.removeCallbacks(watchdog)
            synchronized(queue) { busy = false }
            when (st) {
                BluetoothGatt.GATT_SUCCESS -> { failCount = 0; ui(lastLabel.ifEmpty { "Bağlı" }) }
                5, 15 -> { isOn = false; sentBri = -1; ui("Eşleşme gerekiyor ($st), eşleşiliyor... onay çıkarsa kabul edin"); g.device.createBond() }
                else -> ui("Yazma hatası ($st)")
            }
            pump()
        }
    }

    private fun resetWriteState() {
        handler.removeCallbacks(watchdog); handler.removeCallbacks(pumpRun)
        synchronized(queue) { queue.clear(); busy = false }
        readWait = null; stateCb = null
        failCount = 0; isOn = false; sentBri = -1
    }

    // Yanıt gelmezse kuyruk sonsuza kadar kilitlenmesin
    private val watchdog = Runnable {
        synchronized(queue) { busy = false }
        ui("Lamba yanıt vermedi, devam ediliyor")
        if (readWait != null) finishRead()
        pump()
    }
    private val pumpRun = Runnable { pump() }

    private fun onReadDone(c: BluetoothGattCharacteristic, v: ByteArray?, st: Int) {
        handler.removeCallbacks(watchdog)
        synchronized(queue) { busy = false }
        var done = false
        synchronized(readVals) {
            val w = readWait
            if (w != null && w.remove(c.uuid)) {
                readVals[c.uuid] = if (st == BluetoothGatt.GATT_SUCCESS) v?.copyOf() else null
                done = w.isEmpty()
            }
        }
        if (done) finishRead()
        pump()
    }

    private fun finishRead() {
        var cb: ((Map<UUID, ByteArray?>) -> Unit)? = null
        var snap: Map<UUID, ByteArray?> = emptyMap()
        synchronized(readVals) { cb = stateCb; stateCb = null; readWait = null; snap = HashMap(readVals) }
        val c = cb; val m = snap
        runOnUiThread { c?.invoke(m) }
    }

    // Lambanın parlaklık değerini okur.
    // Okuma istekleri kuyruktaki yazmalardan sonra çalışır.
    private fun readState(cb: (Map<UUID, ByteArray?>) -> Unit) {
        val ids = listOf(BRI).filter { chars[it] != null }
        if (ids.isEmpty()) { cb(emptyMap()); return }
        synchronized(readVals) { readVals.clear(); readWait = ids.toMutableSet(); stateCb = cb }
        ids.forEach { write(it, ByteArray(0)) }
    }

    private fun write(id: UUID, b: ByteArray) {
        synchronized(queue) {
            // Renk ve parlaklıkta sadece en son değer önemli: eskileri at (kuyruk şişmesin)
            if (b.isNotEmpty() && (id == COLOR || id == BRI || id == TEMP)) queue.removeAll { it.first == id && it.second.isNotEmpty() }
            queue.addLast(id to b)
        }
        pump()
    }

    private fun pump() {
        synchronized(queue) {
            if (busy || queue.isEmpty()) return
            val wait = lastWriteAt + gapMs - SystemClock.uptimeMillis()
            if (wait > 0) { handler.removeCallbacks(pumpRun); handler.postDelayed(pumpRun, wait); return }
            val item = queue.removeFirst()
            val c = chars[item.first]
            val g = gatt
            if (c == null || g == null) { ui("Özellik bulunamadı: ${item.first.toString().take(8)}"); return }
            busy = true                       // ÖNCE işaretle: callback çok hızlı gelirse yarışma olmasın
            lastWriteAt = SystemClock.uptimeMillis()
            @Suppress("DEPRECATION") val ok =
                if (item.second.isEmpty()) g.readCharacteristic(c)
                else run { c.value = item.second; g.writeCharacteristic(c) }
            if (ok) {
                handler.removeCallbacks(watchdog); handler.postDelayed(watchdog, 2500)
            } else {
                busy = false
                if (++failCount <= 5) { queue.addFirst(item); handler.removeCallbacks(pumpRun); handler.postDelayed(pumpRun, 300) }
                else { failCount = 0; ui("Yazma başlatılamadı, atlandı") }
            }
        }
    }

    // ---------- Color ----------
    private fun lin(c: Float) = if (c > 0.04045f) ((c + 0.055f) / 1.055f).toDouble().pow(2.4) else (c / 12.92f).toDouble()

    private fun u16(v: Double): List<Byte> { val i = (v.coerceIn(0.0, 1.0) * 65535).toInt(); return listOf((i and 0xFF).toByte(), (i shr 8).toByte()) }

    private fun setRgb(color: Int, b2: Int = bri) {
        val r = lin(Color.red(color) / 255f); val g = lin(Color.green(color) / 255f); val b = lin(Color.blue(color) / 255f)
        val X = r * 0.664511 + g * 0.154324 + b * 0.162028
        val Y = r * 0.283881 + g * 0.668433 + b * 0.047685
        val Z = r * 0.000088 + g * 0.072310 + b * 0.986039
        val sum = X + Y + Z
        if (!isOn) { write(POWER, byteArrayOf(1)); isOn = true }
        write(COLOR, (u16(X / sum) + u16(Y / sum)).toByteArray())
        if (sentBri != b2) { write(BRI, byteArrayOf(b2.toByte())); sentBri = b2 }
    }

    private val handler = Handler(Looper.getMainLooper())

    // Ressamların en sevdiği 45 renk (klasik sanatçı pigmentleri); satırda 4
    private val palette = listOf(
        // mavi - yeşil
        "Ultramarin Mavi" to "#2A3BE0", "Kobalt Mavisi" to "#0047AB", "Serulyen Mavisi" to "#2A7FBA", "Prusya Mavisi" to "#1B5E8C", "Gök Mavisi" to "#87CEEB",
        "Kraliyet Mavisi" to "#4169E1", "Azur" to "#007FFF", "Turkuaz" to "#30D5C8", "Viridian" to "#40826D", "Zümrüt Yeşili" to "#50C878",
        "Yaprak Yeşili" to "#3CB043", "Sap Yeşili" to "#4F7942", "Zeytin Yeşili" to "#6B8E23", "Çam Yeşili" to "#01796F", "Adaçayı" to "#9CAF88",
        // sarı - turuncu - kırmızı
        "Limon Sarısı" to "#FFF44F", "Kadmiyum Sarısı" to "#FFE600", "Napoli Sarısı" to "#FADA5E", "Altın Sarısı" to "#FFD700", "Hint Sarısı" to "#E3A857",
        "Sarı Oker" to "#CC7722", "Kehribar" to "#FFBF00", "Kadmiyum Turuncusu" to "#ED872D", "Mandalina" to "#FF9966", "Yanık Siena" to "#E97451",
        "Vermilyon" to "#E34234", "Kadmiyum Kırmızısı" to "#E30022", "Alizarin Kırmızısı" to "#E32636", "Karmin" to "#C41E3A", "Venedik Kırmızısı" to "#C80815",
        // pembe - mor - beyaz tonları
        "Madder Gülü" to "#E8527A", "Kinakridon Magenta" to "#D6338A", "Fuşya" to "#FF1493", "Gül Kurusu" to "#D8869A", "Menekşe Moru" to "#8F00FF",
        "İndigo" to "#5D3FD3", "Mangan Moru" to "#9966CC", "Lavanta" to "#B57EDC", "Eflatun" to "#E0B0FF", "Erik" to "#B05AC0",
        "Şeftali" to "#FFCBA4", "Sıcak Beyaz" to "#FFC58F", "Titanyum Beyazı" to "#FFFFFF", "Soğuk Beyaz" to "#C9E2FF", "Ham Siena" to "#B5651D"
    )

    private fun showPicker() {
        root.removeAllViews()
        val cols = 4
        val size = (resources.displayMetrics.widthPixels - 48) / cols
        val grid = android.widget.GridLayout(this).apply { columnCount = cols }
        for ((name, hex) in palette) {
            val col = Color.parseColor(hex)
            grid.addView(button("", col, w = size - 16, h = size - 16) {
                lastLabel = name; setRgb(col); ui(name)
            })
        }
        root.addView(grid)
    }

    // ---------- Ses tuşları = parlaklık ----------
    private fun isVolume(k: Int) = k == KeyEvent.KEYCODE_VOLUME_UP || k == KeyEvent.KEYCODE_VOLUME_DOWN

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (!isVolume(keyCode) || chars[BRI] == null) return super.onKeyDown(keyCode, event)
        val step = if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) 25 else -25
        bri = (bri + step).coerceIn(1, 254)
        if (!isOn) { write(POWER, byteArrayOf(1)); isOn = true }
        write(BRI, byteArrayOf(bri.toByte())); sentBri = bri
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        if (isVolume(keyCode) && chars[BRI] != null) true else super.onKeyUp(keyCode, event)

    override fun onDestroy() { unregisterBond(); stopScan(); gatt?.close(); super.onDestroy() }
}
