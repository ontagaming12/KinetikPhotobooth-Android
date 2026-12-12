package id.kinetik.photobooth

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.print.PrintAttributes
import android.print.PrintManager
import android.provider.MediaStore
import android.util.Base64
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.documentfile.provider.DocumentFile
import androidx.webkit.WebViewAssetLoader
import org.json.JSONObject
import java.io.File

class MainActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var usb: UsbManager
    @Volatile private var cam: Ptp? = null
    @Volatile private var live = false
    private var liveGen = 0
    private var fileCb: ValueCallback<Array<Uri>>? = null
    private val logBuf = StringBuilder()
    private val ACTION = "id.kinetik.photobooth.USB_PERM"
    private val pub by lazy { File(cacheDir, "pub").also { it.mkdirs() } }
    private val prefs by lazy { getSharedPreferences("kinetik", MODE_PRIVATE) }

    private fun log(s: String) { synchronized(logBuf) { logBuf.append(s).append('\n') } }
    private fun js(code: String) { runOnUiThread { web.evaluateJavascript(code, null) } }

    private val permReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) { connect() }
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val lastCrash = prefs.getString("crash", null)
        Thread.setDefaultUncaughtExceptionHandler { _, e ->
            try { prefs.edit().putString("crash", android.util.Log.getStackTraceString(e)).commit() } catch (_: Throwable) {}
            android.os.Process.killProcess(android.os.Process.myPid())
        }
        if (lastCrash != null) {
            prefs.edit().remove("crash").commit()
            val tv = android.widget.TextView(this)
            tv.text = "Aplikasi sebelumnya crash. Screenshot layar ini lalu kirim ke developer:\n\n" + lastCrash
            tv.textSize = 11f
            tv.setPadding(24, 64, 24, 24)
            val sv = android.widget.ScrollView(this)
            sv.addView(tv)
            setContentView(sv)
            return
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        usb = getSystemService(USB_SERVICE) as UsbManager
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
        val f = IntentFilter(ACTION)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(permReceiver, f, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(permReceiver, f)

        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .addPathHandler("/cache/", WebViewAssetLoader.InternalStoragePathHandler(this, pub))
            .build()
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.mediaPlaybackRequiresUserGesture = false
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(v: WebView, r: WebResourceRequest): WebResourceResponse? =
                loader.shouldInterceptRequest(r.url)
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(r: PermissionRequest) { runOnUiThread { r.grant(r.resources) } }
            override fun onShowFileChooser(w: WebView, cb: ValueCallback<Array<Uri>>, p: FileChooserParams): Boolean {
                fileCb?.onReceiveValue(null); fileCb = cb
                return try { startActivityForResult(p.createIntent(), 2); true } catch (e: Exception) { fileCb = null; false }
            }
        }
        web.addJavascriptInterface(Bridge(), "AndroidCam")
        setContentView(web)
        web.loadUrl("https://appassets.androidplatform.net/assets/index.html")
        connect()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        if (req == 2) { fileCb?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(res, data)); fileCb = null }
        if (req == 3 && res == RESULT_OK && data?.data != null) {
            val u = data.data!!
            contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            prefs.edit().putString("tree", u.toString()).apply()
            js("window.__folder&&window.__folder(${JSONObject.quote(folderName())})")
        }
    }

    override fun onNewIntent(i: Intent) { super.onNewIntent(i); connect() }
    override fun onDestroy() { live = false; try { unregisterReceiver(permReceiver) } catch (e: Exception) {}; super.onDestroy() }

    private fun treeUri(): Uri? = prefs.getString("tree", null)?.let { Uri.parse(it) }
    private fun folderName(): String = treeUri()?.let { DocumentFile.fromTreeUri(this, it)?.name } ?: ""

    private fun openOut(path: String, mime: String): java.io.OutputStream? {
        val sub = path.substringBeforeLast('/', ""); val name = path.substringAfterLast('/')
        val t = treeUri()
        if (t != null) try {
            var d = DocumentFile.fromTreeUri(this, t) ?: throw Exception("folder tidak valid")
            if (sub.isNotEmpty()) d = d.findFile(sub) ?: d.createDirectory(sub) ?: throw Exception("tidak bisa membuat $sub")
            val f = d.createFile(mime, name) ?: throw Exception("tidak bisa membuat file")
            return contentResolver.openOutputStream(f.uri)
        } catch (e: Exception) { log("Simpan ke folder gagal: $e") }
        val vid = mime.startsWith("video")
        val v = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, (if (vid) "Movies/Kinetik" else "Pictures/Kinetik") + if (sub.isNotEmpty()) "/$sub" else "")
        }
        val u = contentResolver.insert(if (vid) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v) ?: return null
        return contentResolver.openOutputStream(u)
    }
    private fun saveBytes(path: String, bytes: ByteArray): Boolean {
        val o = openOut(path, if (path.endsWith(".png", true)) "image/png" else "image/jpeg") ?: return false
        o.use { it.write(bytes) }
        return true
    }
    private var vout: java.io.OutputStream? = null

    private fun connect() {
        if (!::usb.isInitialized) return
        try { connectInner() } catch (e: Exception) { log("connect gagal: $e") }
    }

    private fun connectInner() {
        val d = usb.deviceList.values.firstOrNull { it.vendorId == 0x04A9 }
        if (d == null) { log("Kamera Canon tidak terdeteksi di USB"); return }
        if (!usb.hasPermission(d)) {
            val pi = PendingIntent.getBroadcast(this, 0, Intent(ACTION).setPackage(packageName), PendingIntent.FLAG_MUTABLE)
            usb.requestPermission(d, pi); return
        }
        open(d)
    }

    private fun open(d: UsbDevice) {
        Thread {
            try {
                val conn = usb.openDevice(d) ?: throw Exception("openDevice gagal")
                var ifc: UsbInterface? = null
                for (i in 0 until d.interfaceCount) if (d.getInterface(i).interfaceClass == 6) ifc = d.getInterface(i)
                if (ifc == null) throw Exception("Tidak ada interface PTP. Set kamera ke Photo Import/Remote Control")
                conn.claimInterface(ifc, true)
                var inE: UsbEndpoint? = null; var outE: UsbEndpoint? = null; var evE: UsbEndpoint? = null
                for (k in 0 until ifc.endpointCount) {
                    val e = ifc.getEndpoint(k)
                    if (e.type == UsbConstants.USB_ENDPOINT_XFER_BULK && e.direction == UsbConstants.USB_DIR_IN) inE = e
                    else if (e.type == UsbConstants.USB_ENDPOINT_XFER_BULK) outE = e
                    else if (e.type == UsbConstants.USB_ENDPOINT_XFER_INT) evE = e
                }
                val p = Ptp(conn, inE!!, outE!!, evE, ::log)
                p.open(); cam = p
                log("Tersambung ke ${d.productName ?: "kamera Canon"}")
                js("window.__camReady&&window.__camReady()")
            } catch (e: Exception) { cam = null; log("Gagal menyambung: $e") }
        }.start()
    }

    inner class Bridge {
        @JavascriptInterface fun connected(): Boolean = cam != null
        @JavascriptInterface fun reconnect() { runOnUiThread { connect() } }
        @JavascriptInterface fun log(): String = synchronized(logBuf) { logBuf.toString() }

        @JavascriptInterface fun shoot() {
            Thread {
                val ok = try {
                    val p = cam ?: throw Exception("Kamera belum tersambung")
                    File(pub, "shot.jpg").writeBytes(p.shoot()); true
                } catch (e: Exception) { log("Jepret gagal: $e"); false }
                js("window.__shot&&window.__shot($ok)")
            }.start()
        }

        @JavascriptInterface fun liveStart() {
            val g = ++liveGen; live = true
            Thread {
                val tmp = File(pub, "live.tmp"); val dst = File(pub, "live.jpg"); var fails = 0
                while (live && g == liveGen) {
                    try {
                        val p = cam
                        if (p == null) { Thread.sleep(500); continue }
                        val f = p.liveFrame()
                        if (f == null) Thread.sleep(100) else { tmp.writeBytes(f); tmp.renameTo(dst); fails = 0 }
                    } catch (e: Exception) { if (fails++ % 20 == 0) log("Live view: $e"); Thread.sleep(300) }
                }
            }.start()
        }
        @JavascriptInterface fun liveStop() { live = false }

        @JavascriptInterface fun pickFolder() {
            runOnUiThread {
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION), 3)
            }
        }
        @JavascriptInterface fun folderName(): String = this@MainActivity.folderName()
        @JavascriptInterface fun save(path: String, b64: String): Boolean {
            return try { saveBytes(path, Base64.decode(b64, Base64.DEFAULT)) } catch (e: Exception) { log("Simpan gagal: $e"); false }
        }

        @JavascriptInterface fun saveStart(path: String, mime: String) {
            try { vout?.close(); vout = openOut(path, mime) } catch (e: Exception) { log("Simpan video gagal: $e") }
        }
        @JavascriptInterface fun saveChunk(b64: String) {
            try { vout?.write(Base64.decode(b64, Base64.DEFAULT)) } catch (e: Exception) { log("Tulis video gagal: $e") }
        }
        @JavascriptInterface fun saveEnd() { try { vout?.close() } catch (e: Exception) {}; vout = null }

        @JavascriptInterface fun print(paper: String) {
            runOnUiThread {
                val pm = getSystemService(PRINT_SERVICE) as PrintManager
                val size = if (paper == "a4") PrintAttributes.MediaSize.ISO_A4 else PrintAttributes.MediaSize.NA_INDEX_4X6
                val at = PrintAttributes.Builder().setMediaSize(size).setMinMargins(PrintAttributes.Margins.NO_MARGINS).build()
                pm.print("Kinetik Photobooth", web.createPrintDocumentAdapter("Kinetik"), at)
            }
        }
        @JavascriptInterface fun ipp(ip: String, paper: String, copies: Int, b64: String) {
            Thread {
                var msg: String
                val ok = try {
                    val r = Ipp.print(ip, paper, copies, Base64.decode(b64, Base64.DEFAULT)); msg = r.second; r.first
                } catch (e: Exception) { msg = e.toString(); false }
                log("Cetak IPP: $ok $msg")
                js("window.__ipp&&window.__ipp($ok,${JSONObject.quote(msg)})")
            }.start()
        }
    }
}
