package id.kinetik.photobooth

import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PtpException(m: String) : Exception(m)

/** Klien PTP minimal untuk Canon EOS (R50) lewat USB. Belum diuji di R50: lihat log kamera di aplikasi. */
class Ptp(
    private val c: UsbDeviceConnection, private val inE: UsbEndpoint,
    private val outE: UsbEndpoint, private val evE: UsbEndpoint?, private val log: (String) -> Unit
) {
    class Resp(val code: Int, val params: IntArray, val data: ByteArray?)
    private class Ct(val type: Int, val code: Int, val payload: ByteArray)
    private val LE = ByteOrder.LITTLE_ENDIAN
    private var tid = 0
    private var eos = false
    private var lv = false
    private var liveErr = 0
    private var frames = 0
    @Volatile var both = false   // true = live view juga di layar kamera (uji coba)
    var ops: Set<Int> = emptySet()

    private fun i32(a: ByteArray, o: Int) = ByteBuffer.wrap(a).order(LE).getInt(o)
    private fun write(a: ByteArray) { if (c.bulkTransfer(outE, a, a.size, 8000) != a.size) throw PtpException("tulis USB gagal") }

    private fun read(timeout: Int): Ct {
        val out = ByteArrayOutputStream(); val buf = ByteArray(16384); var total = -1
        while (total < 0 || out.size() < total) {
            val n = c.bulkTransfer(inE, buf, buf.size, timeout)
            if (n < 0) throw PtpException("baca USB gagal/timeout")
            out.write(buf, 0, n)
            if (total < 0 && out.size() >= 4) total = i32(out.toByteArray(), 0)
        }
        val a = out.toByteArray(); val b = ByteBuffer.wrap(a).order(LE)
        return Ct(b.getShort(4).toInt(), b.getShort(6).toInt() and 0xFFFF, a.copyOfRange(12, minOf(total, a.size)))
    }

    private fun once(code: Int, p: IntArray, timeout: Int, data: ByteArray?): Resp {
        val len = 12 + 4 * p.size
        val b = ByteBuffer.allocate(len).order(LE)
        b.putInt(len); b.putShort(1); b.putShort(code.toShort()); b.putInt(++tid); p.forEach { b.putInt(it) }
        write(b.array())
        if (data != null) {
            val d = ByteBuffer.allocate(12 + data.size).order(LE)
            d.putInt(12 + data.size); d.putShort(2); d.putShort(code.toShort()); d.putInt(tid); d.put(data)
            write(d.array())
        }
        var got: ByteArray? = null
        while (true) {
            val ct = read(timeout)
            if (ct.type == 2) got = ct.payload
            else if (ct.type == 3) {
                val bb = ByteBuffer.wrap(ct.payload).order(LE)
                return Resp(ct.code, IntArray(ct.payload.size / 4) { bb.getInt(it * 4) }, got)
            }
        }
    }

    @Synchronized
    fun tx(code: Int, vararg p: Int, timeout: Int = 8000, data: ByteArray? = null): Resp {
        var r = once(code, p, timeout, data); var n = 0
        while (r.code == 0x2019 && n++ < 10) { Thread.sleep(150); r = once(code, p, timeout, data) }
        return r
    }

    private fun ok(r: Resp, what: String): Resp {
        log("$what -> %04X".format(r.code))
        if (r.code != 0x2001) throw PtpException("$what ditolak kamera (%04X)".format(r.code))
        return r
    }

    private fun setProp(prop: Int, value: Int): Resp {
        val d = ByteBuffer.allocate(12).order(LE); d.putInt(12); d.putInt(prop); d.putInt(value)
        return tx(0x9110, data = d.array())
    }

    @Synchronized
    fun open() {
        val r = tx(0x1002, 1); log("OpenSession -> %04X".format(r.code))
        val d = tx(0x1001).data ?: throw PtpException("DeviceInfo kosong")
        val b = ByteBuffer.wrap(d).order(LE); var o = 8
        fun skipStr() { o += 1 + 2 * (d[o].toInt() and 0xFF) }
        skipStr(); o += 2
        val n = b.getInt(o); o += 4
        ops = (0 until n).map { b.getShort(o + 2 * it).toInt() and 0xFFFF }.toSet()
        log("Perintah didukung: " + ops.sortedBy { it }.joinToString(" ") { "%04X".format(it) })
    }

    private fun initEos() {
        if (eos) return
        ok(tx(0x9114, 1), "SetRemoteMode"); ok(tx(0x9115, 1), "SetEventMode"); eos = true; tx(0x9116)
    }

    /** Satu frame live view (JPEG) dari kamera, atau null kalau belum siap. */
    @Synchronized
    fun liveFrame(): ByteArray? {
        if (0x9153 !in ops) throw PtpException("Kamera tidak menawarkan live view lewat USB")
        initEos()
        if (!lv) {
            try { setProp(0xD1B1, 1) } catch (e: Exception) {}
            var lr = setProp(0xD1B0, if (both) 3 else 2)
            if (both && lr.code != 0x2001) {
                log("Kamera menolak live view di layar kamera (%04X), pakai mode PC saja".format(lr.code))
                both = false; lr = setProp(0xD1B0, 2)
            }
            log("Live view -> %04X (%s)".format(lr.code, if (both) "PC + layar kamera" else "PC")); lv = true; Thread.sleep(300)
        }
        if (++frames % 60 == 0) tx(0x9116)         // kuras antrean event kamera supaya tidak menumpuk
        val r = tx(0x9153, 0x00200000)
        val d = r.data
        if (r.code != 0x2001 || d == null) { if (++liveErr > 30) { lv = false; liveErr = 0 }; return null }
        liveErr = 0
        var s = -1
        for (k in 0 until d.size - 3) if (d[k] == 0xFF.toByte() && d[k + 1] == 0xD8.toByte() && d[k + 2] == 0xFF.toByte()) { s = k; break }
        if (s < 0) return null
        var e = -1
        for (k in d.size - 2 downTo s) if (d[k] == 0xFF.toByte() && d[k + 1] == 0xD9.toByte()) { e = k + 2; break }
        return if (e > s) d.copyOfRange(s, e) else null
    }

    @Synchronized
    fun resetLive() { lv = false }

    /** Matikan live view di kamera supaya layar kamera normal kembali. */
    @Synchronized
    fun stopLive() { if (lv) { try { setProp(0xD1B0, 0) } catch (e: Exception) {}; lv = false } }

    @Synchronized
    fun shoot(): ByteArray = try { shootOnce() } catch (e: Exception) {
        log("Jepret gagal ($e), coba ulang tanpa live view")
        if (lv) { try { setProp(0xD1B0, 0) } catch (x: Exception) {}; lv = false }
        shootOnce()
    }

    private fun shootOnce(): ByteArray {
        val handle: Int
        if (0x9128 in ops) {                       // jalur Canon EOS
            initEos()
            ok(tx(0x9128, 3, 0), "RemoteReleaseOn"); ok(tx(0x9129, 3), "RemoteReleaseOff")
            handle = waitCanon()
        } else if (0x100E in ops) {                // jalur PTP standar
            ok(tx(0x100E, 0, 0), "InitiateCapture"); handle = waitStd()
        } else throw PtpException("Kamera tidak mendukung perintah jepret lewat USB")
        lv = false                                 // live view dicek ulang setelah jepret
        return download(handle)
    }

    private fun isJpeg(oid: Int): Boolean = try {
        val d = tx(0x1008, oid).data; d != null && (ByteBuffer.wrap(d).order(LE).getShort(4).toInt() and 0xFFFF) == 0x3801
    } catch (e: Exception) { true }

    private fun waitCanon(): Int {
        val end = System.currentTimeMillis() + 15000
        while (System.currentTimeMillis() < end) {
            Thread.sleep(250)
            val d = tx(0x9116).data ?: continue
            var o = 0
            while (o + 8 <= d.size) {
                val sz = i32(d, o); val ty = i32(d, o + 4); if (sz < 8) break
                if ((ty == 0xC181 || ty == 0xC1A7) && o + 12 <= d.size) {
                    val oid = i32(d, o + 8); log("ObjectAdded %08X".format(oid)); if (isJpeg(oid)) return oid
                }
                o += sz
            }
        }
        throw PtpException("Foto baru tidak muncul dalam 15 detik")
    }

    private fun waitStd(): Int {
        val e = evE ?: throw PtpException("Tidak ada endpoint event"); val buf = ByteArray(64)
        val end = System.currentTimeMillis() + 15000
        while (System.currentTimeMillis() < end) {
            val n = c.bulkTransfer(e, buf, buf.size, 300)
            if (n >= 16 && (ByteBuffer.wrap(buf).order(LE).getShort(6).toInt() and 0xFFFF) == 0x4002) return i32(buf, 12)
        }
        throw PtpException("Foto baru tidak muncul dalam 15 detik")
    }

    private fun download(oid: Int): ByteArray {
        val r = tx(0x1009, oid, timeout = 30000)
        log("GetObject -> %04X".format(r.code))
        var bytes = r.data
        if (r.code != 0x2001 || bytes == null) {       // cadangan: GetPartialObject Canon
            val out = ByteArrayOutputStream(); var off = 0; val chunk = 1 shl 20
            while (true) {
                val p = tx(0x9107, oid, off, chunk, timeout = 30000)
                val d = p.data ?: break
                out.write(d); off += d.size
                if (d.size < chunk) break
            }
            bytes = out.toByteArray()
        }
        try { tx(0x9117, oid) } catch (e: Exception) {}
        if (bytes == null || bytes.size < 1000) throw PtpException("Gagal mengunduh foto")
        log("Foto diterima: ${bytes.size} byte")
        return bytes
    }
}
