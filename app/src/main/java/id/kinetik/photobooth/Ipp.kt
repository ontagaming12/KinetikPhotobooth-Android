package id.kinetik.photobooth

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

/** Cetak langsung ke printer jaringan (Epson L565 mendukung AirPrint/Mopria = IPP) tanpa dialog Android. */
object Ipp {
    fun print(host: String, paper: String, copies: Int, jpeg: ByteArray): Pair<Boolean, String> {
        val media = if (paper == "a4") "iso_a4_210x297mm" else "na_index-4x6_4x6in"
        var last = "tidak ada respons"
        for (path in listOf("/ipp/print", "/ipp", "/")) {
            val body = build("ipp://$host:631$path", media, copies, jpeg)
            try {
                val c = URL("http://$host:631$path").openConnection() as HttpURLConnection
                c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 5000; c.readTimeout = 60000
                c.setRequestProperty("Content-Type", "application/ipp")
                c.setFixedLengthStreamingMode(body.size)
                c.outputStream.use { it.write(body) }
                if (c.responseCode == 200) {
                    val r = c.inputStream.readBytes()
                    val st = ((r[2].toInt() and 0xFF) shl 8) or (r[3].toInt() and 0xFF)
                    if (st <= 0x00FF) return true to "OK (%04X) %s".format(st, path)
                    last = "status IPP %04X di %s".format(st, path)
                } else last = "HTTP ${c.responseCode} di $path"
            } catch (e: Exception) { last = e.toString() }
        }
        return false to last
    }

    private fun build(uri: String, media: String, copies: Int, jpeg: ByteArray): ByteArray {
        val o = ByteArrayOutputStream()
        fun b(v: Int) = o.write(v)
        fun s(v: Int) { o.write(v shr 8 and 0xFF); o.write(v and 0xFF) }
        fun attr(tag: Int, name: String, v: ByteArray) { b(tag); s(name.length); o.write(name.toByteArray()); s(v.size); o.write(v) }
        fun str(tag: Int, name: String, v: String) = attr(tag, name, v.toByteArray())
        fun int(tag: Int, name: String, v: Int) = attr(tag, name, byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte()))
        b(1); b(1); s(2); s(0); s(1)                       // IPP 1.1, Print-Job, request-id 1
        b(1)                                               // operation-attributes
        str(0x47, "attributes-charset", "utf-8"); str(0x48, "attributes-natural-language", "en")
        str(0x45, "printer-uri", uri); str(0x42, "requesting-user-name", "kinetik"); str(0x49, "document-format", "image/jpeg")
        b(2)                                               // job-attributes
        int(0x21, "copies", copies); str(0x44, "media", media); str(0x44, "print-scaling", "fill"); int(0x23, "print-quality", 5)
        b(3); o.write(jpeg)
        return o.toByteArray()
    }
}
