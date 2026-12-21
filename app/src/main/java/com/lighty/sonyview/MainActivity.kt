package com.lighty.sonyview

import android.app.Activity
import android.content.Context
import android.graphics.*
import android.net.*
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.*
import java.net.HttpURLConnection
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.URL
import android.net.wifi.WifiManager


class LiveView(c: Context) : View(c) {
    @Volatile var bmp: Bitmap? = null
    @Volatile var msg = "Join the camera's Wi-Fi, then tap Connect"
    var grid = false
    var guide = 0
    @Volatile var info = ""
    @Volatile var rec = false
    var onTap: ((Float, Float) -> Unit)? = null
    private var fx = -1f; private var fy = -1f; private var ft = 0L
    private val imgRect = RectF()
    private val ip = Paint().apply { color = Color.WHITE; textSize = 34f; isAntiAlias = true; setShadowLayer(4f, 0f, 0f, Color.BLACK) }
    private val recP = Paint().apply { color = Color.RED; isAntiAlias = true }
    private val box = Paint().apply { color = Color.YELLOW; style = Paint.Style.STROKE; strokeWidth = 4f }
    val ratios = floatArrayOf(0f, 2.39f, 1.78f, 1.85f, 1.33f)
    private val t = Paint().apply { color = Color.WHITE; textSize = 32f; isAntiAlias = true; textAlign = Paint.Align.CENTER }
    private val line = Paint().apply { color = Color.argb(160, 255, 255, 255); strokeWidth = 2f }
    private val dim = Paint().apply { color = Color.argb(170, 0, 0, 0) }

    override fun onDraw(cv: Canvas) {
        cv.drawColor(Color.BLACK)
        val b = bmp
        if (b == null) {
            val lines = msg.split("\n").flatMap { it.chunked(55) }
            lines.forEachIndexed { i, ln -> cv.drawText(ln, width / 2f, height / 2f + (i - lines.size / 2) * 44f, t) }
            return
        }
        val s = minOf(width / b.width.toFloat(), height / b.height.toFloat())
        val dw = b.width * s; val dh = b.height * s
        val l = (width - dw) / 2; val tp = (height - dh) / 2
        imgRect.set(l, tp, l + dw, tp + dh)
        cv.drawBitmap(b, null, imgRect, null)
        if (grid) for (i in 1..2) {
            cv.drawLine(l + dw * i / 3, tp, l + dw * i / 3, tp + dh, line)
            cv.drawLine(l, tp + dh * i / 3, l + dw, tp + dh * i / 3, line)
        }
        val a = ratios[guide]
        if (a > 0) {
            var gw = dw; var gh = dw / a
            if (gh > dh) { gh = dh; gw = dh * a }
            val gl = (width - gw) / 2; val gt = (height - gh) / 2
            cv.drawRect(l, tp, l + dw, gt, dim); cv.drawRect(l, gt + gh, l + dw, tp + dh, dim)
            cv.drawRect(l, gt, gl, gt + gh, dim); cv.drawRect(gl + gw, gt, l + dw, gt + gh, dim)
        }
        cv.drawText(info, l + 16, tp + 44, ip)
        if (rec) { cv.drawCircle(l + dw - 40, tp + 36, 14f, recP); cv.drawText("REC", l + dw - 120, tp + 46, ip) }
        if (fx >= 0 && System.currentTimeMillis() - ft < 1500) cv.drawRect(fx - 50, fy - 50, fx + 50, fy + 50, box)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.action == MotionEvent.ACTION_UP && bmp != null && imgRect.contains(e.x, e.y)) {
            fx = e.x; fy = e.y; ft = System.currentTimeMillis()
            onTap?.invoke((e.x - imgRect.left) / imgRect.width() * 100, (e.y - imgRect.top) / imgRect.height() * 100)
            invalidate()
        }
        return true
    }
}

class MainActivity : Activity() {
    lateinit var view: LiveView
    @Volatile var running = false
    @Volatile var net: Network? = null
    @Volatile var base = ""
    @Volatile var recording = false
    var cb: ConnectivityManager.NetworkCallback? = null
    var zebra = false; var peak = false; var fcolor = false

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        view = LiveView(this)
        val root = FrameLayout(this); root.addView(view)
        val bar = LinearLayout(this)
        fun btn(txt: String, f: (Button) -> Unit) = Button(this).apply {
            text = txt; textSize = 12f; alpha = 0.8f; setOnClickListener { f(this) }; bar.addView(this)
        }
        fun tog(txt: String, get: () -> Boolean, set: (Boolean) -> Unit) = btn(txt) { it.alpha = if (!get()) 1f else 0.5f; set(!get()) }.also { it.alpha = 0.5f }
        btn("Connect") { connect() }
        tog("Grid", { view.grid }) { view.grid = it; view.postInvalidate() }
        btn("Guide: off") { it.text = "Guide: " + listOf("off", "2.39", "16:9", "1.85", "4:3")[(++view.guide) % 5].also { _ -> view.guide %= 5 }; view.invalidate() }
        tog("Zebra", { zebra }) { zebra = it }
        tog("Peaking", { peak }) { peak = it }
        tog("False color", { fcolor }) { fcolor = it }
        btn("REC") { toggleRec(it) }
        view.onTap = { x, y ->
            net?.let { n -> Thread {
                try {
                    val r = rpc(n, "setTouchAFPosition", x.toDouble(), y.toDouble())
                    if (r.has("error")) toast("Touch AF not supported: " + r.getJSONArray("error").optString(1))
                } catch (e: Exception) { toast("AF error: ${e.message}") }
            }.start() }
        }
        root.addView(bar, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
        setContentView(root)
    }

    fun connect() {
        stop()
        recording = false; view.rec = false
        view.msg = "Connecting..."; view.bmp = null; view.postInvalidate()
        val cm = getSystemService(ConnectivityManager::class.java)
        val c = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(n: Network) { net = n; running = true; Thread { run(n) }.start() }
        }
        cb = c
        cm.requestNetwork(NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(), c)
    }

    fun stop() {
        running = false
        cb?.let { try { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) } catch (_: Exception) {} }
        cb = null
    }

    override fun onPause() { super.onPause(); stop() }

    fun rpc(n: Network, method: String, vararg params: Any): JSONObject {
        val c = n.openConnection(URL("$base/camera")) as HttpURLConnection
        c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 5000; c.readTimeout = 10000
        c.outputStream.write(JSONObject().put("method", method).put("params", JSONArray().also { a -> params.forEach { a.put(it) } }).put("id", 1).put("version", "1.0").toString().toByteArray())
        return JSONObject(c.inputStream.bufferedReader().readText())
    }

    fun toast(s: String) = runOnUiThread { Toast.makeText(this, s, Toast.LENGTH_SHORT).show() }

    fun toggleRec(b: Button) {
        val n = net ?: return toast("Connect first")
        Thread {
            try {
                if (!recording) {
                    rpc(n, "setShootMode", "movie")
                    val r = rpc(n, "startMovieRec")
                    if (r.has("error")) { toast("Rec failed: " + r.getJSONArray("error").optString(1)); return@Thread }
                    recording = true
                } else {
                    rpc(n, "stopMovieRec"); recording = false
                }
                view.rec = recording; view.postInvalidate()
                runOnUiThread { b.text = if (recording) "STOP" else "REC" }
            } catch (e: Exception) { toast("Error: ${e.message}") }
        }.start()
    }

    fun poll(n: Network) {
        val st = try { rpc(n, "getAvailableExposureCompensation").getJSONArray("result").getInt(3) } catch (_: Exception) { 1 }
        val k = if (st == 2) 0.5 else 1 / 3.0
        fun g(m: String) = try { rpc(n, m).getJSONArray("result").get(0).toString() } catch (_: Exception) { "--" }
        while (running) {
            val ev = try { "%+.1f".format(rpc(n, "getExposureCompensation").getJSONArray("result").getInt(0) * k) } catch (_: Exception) { "--" }
            view.info = "${g("getShutterSpeed")}   f/${g("getFNumber")}   ISO ${g("getIsoSpeedRate")}   EV $ev"
            view.postInvalidate()
            try { Thread.sleep(1500) } catch (_: Exception) {}
        }
    }

    fun discover(n: Network, log: StringBuilder): String? {
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val lock = wm.createMulticastLock("ssdp"); lock.acquire()
            val sock = DatagramSocket()
            try {
                n.bindSocket(sock); sock.soTimeout = 2500
                val q = ("M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\n" +
                    "ST: urn:schemas-sony-com:service:ScalarWebAPI:1\r\n\r\n").toByteArray()
                sock.send(DatagramPacket(q, q.size, InetAddress.getByName("239.255.255.250"), 1900))
                val buf = ByteArray(2048); val pk = DatagramPacket(buf, buf.size); sock.receive(pk)
                val loc = Regex("LOCATION:\\s*(\\S+)", RegexOption.IGNORE_CASE).find(String(buf, 0, pk.length))?.groupValues?.get(1)
                if (loc != null) {
                    val c = n.openConnection(URL(loc)) as HttpURLConnection
                    c.connectTimeout = 4000; c.readTimeout = 4000
                    val xml = c.inputStream.bufferedReader().readText()
                    val u = Regex("ActionList_URL>\\s*([^<\\s]+)").find(xml)?.groupValues?.get(1)
                    if (u != null) { log.append("Found: $u\n"); return u.trimEnd('/') }
                }
            } finally { sock.close(); lock.release() }
        } catch (e: Exception) { log.append("Discovery: ${e.message}\n") }
        for (u in listOf("http://192.168.122.1:8080/sony", "http://192.168.122.1:10000/sony")) {
            try { base = u; rpc(n, "getVersions"); return u }
            catch (e: Exception) { log.append("${u.substringAfter("//").substringBefore("/")}: ${e.message?.substringAfterLast(": ")}\n") }
        }
        return null
    }

    fun run(n: Network) {
        try {
            val log = StringBuilder()
            val found = discover(n, log)
            if (found == null) {
                running = false; view.bmp = null
                view.msg = "Camera not reachable\n$log\nCamera: Ctrl w/ Smartphone, on the shooting screen"
                view.postInvalidate(); return
            }
            base = found
            try { rpc(n, "startRecMode"); Thread.sleep(1500) } catch (_: Exception) {}
            val r = rpc(n, "startLiveview")
            val url = r.getJSONArray("result").getString(0)
            Thread { poll(n) }.start()
            val ins = DataInputStream(BufferedInputStream(n.openConnection(URL(url)).getInputStream(), 65536))
            while (running) {
                val h = ByteArray(8); ins.readFully(h)
                val p = ByteArray(128); ins.readFully(p)
                val size = ((p[4].toInt() and 255) shl 16) or ((p[5].toInt() and 255) shl 8) or (p[6].toInt() and 255)
                val pad = p[7].toInt() and 255
                val d = ByteArray(size); ins.readFully(d)
                ins.readFully(ByteArray(pad))
                if ((h[1].toInt() and 255) == 1) {
                    val bm = BitmapFactory.decodeByteArray(d, 0, size) ?: continue
                    view.bmp = process(bm); view.postInvalidate()
                }
            }
        } catch (e: Exception) {
            if (running) { view.bmp = null; view.msg = "Failed: ${e.message}\nAPI: $base"; view.postInvalidate() }
        }
    }

    fun process(src: Bitmap): Bitmap {
        if (!zebra && !peak && !fcolor) return src
        val w = src.width; val h = src.height
        val px = IntArray(w * h); src.getPixels(px, 0, w, 0, 0, w, h)
        val y = IntArray(w * h) { (0.299 * Color.red(px[it]) + 0.587 * Color.green(px[it]) + 0.114 * Color.blue(px[it])).toInt() }
        for (j in 0 until h - 1) for (i in 0 until w - 1) {
            val k = j * w + i; val l = y[k]
            if (fcolor) px[k] = when {
                l < 10 -> Color.rgb(90, 0, 140); l < 30 -> Color.BLUE
                l in 112..128 -> Color.GREEN; l in 170..200 -> Color.rgb(255, 150, 180)
                l >= 250 -> Color.RED; l >= 240 -> Color.YELLOW
                else -> Color.rgb(l, l, l)
            }
            if (zebra && l >= 235 && ((i + j) shr 2 and 1) == 0) px[k] = Color.BLACK
            if (peak && Math.abs(l - y[k + 1]) + Math.abs(l - y[k + w]) > 60) px[k] = Color.rgb(255, 32, 32)
        }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }
}
