package com.example.padbridge

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.hardware.input.InputManager
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * USB gamepad -> (Android InputDevice) -> Bluetooth HID gamepad.
 * Telefon, hedef cihaza (PC, TV, başka telefon...) Bluetooth gamepad olarak görünür.
 * Not: girişler yalnızca uygulama ÖN PLANDAYKEN alınır (ekran açık tutulur).
 */
@SuppressLint("MissingPermission")
class MainActivity : Activity(), InputManager.InputDeviceListener {

    companion object {
        // Rapor (9 bayt, report-ID yok): 16 buton | hat(4bit)+pad(4bit) | X Y Z Rz Rx Ry (8 bit)
        private val HID_DESCRIPTOR = intArrayOf(
            0x05, 0x01, 0x09, 0x05, 0xA1, 0x01,
            0x05, 0x09, 0x19, 0x01, 0x29, 0x10, 0x15, 0x00, 0x25, 0x01, 0x75, 0x01, 0x95, 0x10, 0x81, 0x02,
            0x05, 0x01, 0x09, 0x39, 0x15, 0x01, 0x25, 0x08, 0x75, 0x04, 0x95, 0x01, 0x81, 0x42,
            0x75, 0x04, 0x95, 0x01, 0x81, 0x03,
            0x05, 0x01, 0x09, 0x30, 0x09, 0x31, 0x09, 0x32, 0x09, 0x35, 0x09, 0x33, 0x09, 0x34,
            0x15, 0x00, 0x26, 0xFF, 0x00, 0x75, 0x08, 0x95, 0x06, 0x81, 0x02,
            0xC0
        ).map { it.toByte() }.toByteArray()
    }

    private lateinit var btStatus: TextView
    private lateinit var padInfo: TextView
    private lateinit var liveView: TextView
    private lateinit var deviceSpinner: Spinner

    private val btAdapter: BluetoothAdapter? get() = getSystemService(BluetoothManager::class.java)?.adapter
    private val bonded = mutableListOf<BluetoothDevice>()
    private var hid: BluetoothHidDevice? = null
    private var host: BluetoothDevice? = null
    private var registered = false

    // Anlık gamepad durumu
    private var buttons = 0
    private var dpadMask = 0            // 1=yukarı 2=sağ 4=aşağı 8=sol
    private var hatX = 0
    private var hatY = 0
    private val axes = intArrayOf(128, 128, 128, 128, 0, 0)  // X Y Z Rz Rx(LT) Ry(RT)
    private var lastReport = ByteArray(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildUi()
        (getSystemService(INPUT_SERVICE) as InputManager).registerInputDeviceListener(this, null)
        refreshPads()
        ensurePermissionsThenInit()
    }

    // ---------------------------------------------------------------- UI

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun buildUi() {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(28), dp(16), dp(16))
        }
        col.addView(TextView(this).apply { text = "Pad Köprüsü"; textSize = 24f })

        btStatus = TextView(this).apply { textSize = 15f; setPadding(0, dp(12), 0, dp(4)); text = "Başlatılıyor…" }
        col.addView(btStatus)

        deviceSpinner = Spinner(this)
        col.addView(deviceSpinner)
        col.addView(Button(this).apply {
            text = "Seçili cihaza bağlan"
            setOnClickListener { connectSelected() }
        })
        col.addView(Button(this).apply {
            text = "Telefonu görünür yap (ilk eşleşme için)"
            setOnClickListener { makeDiscoverable() }
        })
        col.addView(Button(this).apply {
            text = "Listeleri yenile"
            setOnClickListener { refreshPads(); refreshBonded() }
        })

        padInfo = TextView(this).apply { textSize = 14f; setPadding(0, dp(16), 0, dp(12)) }
        col.addView(padInfo)

        liveView = TextView(this).apply { typeface = Typeface.MONOSPACE; textSize = 13f; text = "Giriş bekleniyor…" }
        col.addView(liveView)

        setContentView(ScrollView(this).apply { addView(col) })
    }

    private fun refreshPads() {
        val sb = StringBuilder()
        val usb = getSystemService(USB_SERVICE) as UsbManager
        val usbList = usb.deviceList.values

        sb.append("USB'ye bağlı cihazlar:\n")
        if (usbList.isEmpty()) sb.append("  (yok — OTG kablosunu kontrol et)\n")
        for (d in usbList) {
            val name = try { d.productName } catch (e: Exception) { null } ?: "USB cihaz"
            sb.append("  • $name  [%04X:%04X]\n".format(d.vendorId, d.productId))
        }

        sb.append("\nAlgılanan gamepad girişleri:\n")
        var found = false
        for (id in InputDevice.getDeviceIds()) {
            val dev = InputDevice.getDevice(id) ?: continue
            if (!isPad(dev.sources)) continue
            found = true
            val viaUsb = usbList.any { it.vendorId == dev.vendorId && it.productId == dev.productId }
            sb.append("  • ${dev.name}  ${if (viaUsb) "(USB kablo ✓)" else "(USB değil / dahili / BT)"}\n")
        }
        if (!found) sb.append("  (yok)\n")
        padInfo.text = sb.toString()
    }

    private fun refreshBonded() {
        val ad = btAdapter ?: return
        bonded.clear()
        bonded.addAll(ad.bondedDevices ?: emptySet())
        deviceSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            bonded.map { "${it.name ?: "?"}  (${it.address})" }
        )
    }

    private fun updateStatus() {
        val h = host
        btStatus.text = when {
            btAdapter?.isEnabled != true -> "Bluetooth kapalı — açıp uygulamayı yeniden başlat"
            hid == null -> "Bluetooth HID hazırlanıyor / bu telefonda desteklenmiyor"
            !registered -> "HID kaydı bekleniyor…"
            h != null -> "Bağlı: ${h.name ?: h.address}  — girişler aktarılıyor"
            else -> "Hazır. Hedef cihazda “Pad Köprüsü”nü eşleştir/bağlan veya aşağıdan seç."
        }
    }

    // ------------------------------------------------------------ Bluetooth

    private fun neededPermissions(): List<String> =
        if (Build.VERSION.SDK_INT >= 31)
            listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE)
        else emptyList()

    private fun ensurePermissionsThenInit() {
        val missing = neededPermissions().filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) initBluetooth() else requestPermissions(missing.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) initBluetooth()
        else btStatus.text = "Bluetooth izni verilmedi"
    }

    private fun initBluetooth() {
        val ad = btAdapter
        if (ad == null || !ad.isEnabled) { updateStatus(); return }
        refreshBonded()
        ad.getProfileProxy(this, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                if (profile == BluetoothProfile.HID_DEVICE) {
                    hid = proxy as BluetoothHidDevice
                    registerHid()
                }
            }
            override fun onServiceDisconnected(profile: Int) {
                hid = null; registered = false; host = null; updateStatus()
            }
        }, BluetoothProfile.HID_DEVICE)
        updateStatus()
    }

    private fun registerHid() {
        val sdp = BluetoothHidDeviceAppSdpSettings(
            "Pad Köprüsü", "USB gamepad -> Bluetooth", "PadBridge",
            BluetoothHidDevice.SUBCLASS2_GAMEPAD, HID_DESCRIPTOR
        )
        hid?.registerApp(sdp, null, null, mainExecutor, object : BluetoothHidDevice.Callback() {
            override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, registered: Boolean) {
                this@MainActivity.registered = registered
                updateStatus()
            }
            override fun onConnectionStateChanged(device: BluetoothDevice, state: Int) {
                when (state) {
                    BluetoothProfile.STATE_CONNECTED -> { host = device; lastReport = ByteArray(0); push() }
                    BluetoothProfile.STATE_DISCONNECTED -> if (host == device) host = null
                }
                updateStatus()
            }
        })
    }

    private fun connectSelected() {
        val pos = deviceSpinner.selectedItemPosition
        if (pos in bonded.indices) hid?.connect(bonded[pos])
    }

    private fun makeDiscoverable() {
        startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
            .putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 120))
    }

    // --------------------------------------------------------- Gamepad girişi

    private fun isPad(src: Int) =
        (src and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
        (src and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (!isPad(e.source) && (e.source and InputDevice.SOURCE_DPAD) != InputDevice.SOURCE_DPAD)
            return super.dispatchKeyEvent(e)

        val down = e.action == KeyEvent.ACTION_DOWN
        val bit = when (e.keyCode) {
            KeyEvent.KEYCODE_BUTTON_A -> 0
            KeyEvent.KEYCODE_BUTTON_B -> 1
            KeyEvent.KEYCODE_BUTTON_X -> 2
            KeyEvent.KEYCODE_BUTTON_Y -> 3
            KeyEvent.KEYCODE_BUTTON_L1 -> 4
            KeyEvent.KEYCODE_BUTTON_R1 -> 5
            KeyEvent.KEYCODE_BUTTON_L2 -> 6
            KeyEvent.KEYCODE_BUTTON_R2 -> 7
            KeyEvent.KEYCODE_BUTTON_SELECT -> 8
            KeyEvent.KEYCODE_BUTTON_START -> 9
            KeyEvent.KEYCODE_BUTTON_THUMBL -> 10
            KeyEvent.KEYCODE_BUTTON_THUMBR -> 11
            KeyEvent.KEYCODE_BUTTON_MODE -> 12
            else -> -1
        }
        when {
            bit >= 0 -> buttons = if (down) buttons or (1 shl bit) else buttons and (1 shl bit).inv()
            e.keyCode == KeyEvent.KEYCODE_DPAD_UP -> dpad(1, down)
            e.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT -> dpad(2, down)
            e.keyCode == KeyEvent.KEYCODE_DPAD_DOWN -> dpad(4, down)
            e.keyCode == KeyEvent.KEYCODE_DPAD_LEFT -> dpad(8, down)
            else -> return super.dispatchKeyEvent(e)
        }
        push()
        return true
    }

    private fun dpad(mask: Int, down: Boolean) {
        dpadMask = if (down) dpadMask or mask else dpadMask and mask.inv()
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        if ((ev.source and InputDevice.SOURCE_JOYSTICK) != InputDevice.SOURCE_JOYSTICK ||
            ev.action != MotionEvent.ACTION_MOVE) return super.dispatchGenericMotionEvent(ev)

        fun a(axis: Int) = ev.getAxisValue(axis)
        axes[0] = stick(a(MotionEvent.AXIS_X))
        axes[1] = stick(a(MotionEvent.AXIS_Y))
        // Sağ çubuk: cihaza göre Z/RZ veya RX/RY
        axes[2] = stick(if (abs(a(MotionEvent.AXIS_Z)) >= abs(a(MotionEvent.AXIS_RX))) a(MotionEvent.AXIS_Z) else a(MotionEvent.AXIS_RX))
        axes[3] = stick(if (abs(a(MotionEvent.AXIS_RZ)) >= abs(a(MotionEvent.AXIS_RY))) a(MotionEvent.AXIS_RZ) else a(MotionEvent.AXIS_RY))
        axes[4] = trigger(max(a(MotionEvent.AXIS_LTRIGGER), a(MotionEvent.AXIS_BRAKE)))
        axes[5] = trigger(max(a(MotionEvent.AXIS_RTRIGGER), a(MotionEvent.AXIS_GAS)))
        hatX = a(MotionEvent.AXIS_HAT_X).roundToInt()
        hatY = a(MotionEvent.AXIS_HAT_Y).roundToInt()
        push()
        return true
    }

    private fun stick(v: Float): Int {
        val x = if (abs(v) < 0.08f) 0f else v
        return ((x.coerceIn(-1f, 1f) + 1f) * 127.5f).roundToInt()
    }

    private fun trigger(v: Float) = (v.coerceIn(0f, 1f) * 255f).roundToInt()

    private fun hatValue(): Int {
        val dx = (if ((dpadMask and 2) != 0 || hatX > 0) 1 else 0) - (if ((dpadMask and 8) != 0 || hatX < 0) 1 else 0)
        val dy = (if ((dpadMask and 4) != 0 || hatY > 0) 1 else 0) - (if ((dpadMask and 1) != 0 || hatY < 0) 1 else 0)
        return when {
            dx == 0 && dy == -1 -> 1
            dx == 1 && dy == -1 -> 2
            dx == 1 && dy == 0 -> 3
            dx == 1 && dy == 1 -> 4
            dx == 0 && dy == 1 -> 5
            dx == -1 && dy == 1 -> 6
            dx == -1 && dy == 0 -> 7
            dx == -1 && dy == -1 -> 8
            else -> 0
        }
    }

    private fun push() {
        val r = ByteArray(9)
        r[0] = (buttons and 0xFF).toByte()
        r[1] = ((buttons shr 8) and 0xFF).toByte()
        r[2] = hatValue().toByte()
        for (i in 0..5) r[3 + i] = axes[i].toByte()

        liveView.text = "Butonlar: %16s\nHat: %d\nLX %3d  LY %3d\nRX %3d  RY %3d\nLT %3d  RT %3d".format(
            Integer.toBinaryString(buttons).padStart(16, '0'), hatValue(),
            axes[0], axes[1], axes[2], axes[3], axes[4], axes[5]
        )

        if (r.contentEquals(lastReport)) return
        lastReport = r
        val h = hid
        val d = host
        if (h != null && d != null) h.sendReport(d, 0, r)
    }

    // ------------------------------------------------------------ Yaşam döngüsü

    override fun onInputDeviceAdded(deviceId: Int) = refreshPads()
    override fun onInputDeviceRemoved(deviceId: Int) = refreshPads()
    override fun onInputDeviceChanged(deviceId: Int) = refreshPads()

    override fun onDestroy() {
        super.onDestroy()
        (getSystemService(INPUT_SERVICE) as InputManager).unregisterInputDeviceListener(this)
        hid?.let {
            try { it.unregisterApp() } catch (_: Exception) {}
            btAdapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, it)
        }
    }
}
