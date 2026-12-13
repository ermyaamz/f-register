package app.tether.ext

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import app.tether.core.Message
import app.tether.core.ext.ExtensionSession
import app.tether.core.ext.TetherExtension
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.SecureRandom
import java.util.concurrent.Executors

/**
 * `x.tether.files` (Twin "Transfer Files", owner 2026-12-13): photos, videos and files between the iPhone and this
 * phone with no internet. Bluetooth is far too slow for them, so the link only hands over where to find a small HTTP
 * server here (`open` → `{port, token, addrs}`); the bytes go over Wi-Fi: the same Wi-Fi network, or this phone's
 * hotspot with the iPhone joined to it. Every request carries the token (a fresh random one per app run).
 *
 *   GET  /ping                       "ok"
 *   GET  /list?kind=image|video|file&offset=&limit=   [{id, name, size, date, mime, dur?}] newest first
 *   GET  /thumb?kind=&id=            JPEG thumbnail
 *   GET  /file?kind=&id=             the file itself
 *   POST /upload?name=               body = the file; photos → Pictures/Twin, videos → Movies/Twin, others → Download/Twin
 */
class FilesExtension(private val ctx: Context) : TetherExtension {
    override val id = ID
    override val types = setOf(ID, "$ID.open")

    private val token = ByteArray(18).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    @Volatile private var server: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "files").apply { isDaemon = true } }

    override fun onMessage(session: ExtensionSession, message: Message) {
        if (message.id == null || message.re != null) return
        val port = runCatching { ensureServer() }.getOrElse {
            Log.e(TAG, "server", it); session.reply(message, JSONObject().put("err", it.message ?: "server")); return
        }
        val addrs = JSONArray()
        for (a in addresses()) addrs.put(JSONObject().put("iface", a.first).put("ip", a.second))
        session.reply(message, JSONObject().put("port", port).put("token", token).put("addrs", addrs))
    }

    override fun stop() { runCatching { server?.close() }; server = null }

    @Synchronized private fun ensureServer(): Int {
        server?.takeIf { !it.isClosed }?.let { return it.localPort }
        val s = ServerSocket(PORT).apply { reuseAddress = true }
        server = s
        pool.execute {
            while (!s.isClosed) {
                val c = runCatching { s.accept() }.getOrNull() ?: break
                pool.execute { runCatching { handle(c) }.onFailure { Log.w(TAG, "request", it) }; runCatching { c.close() } }
            }
        }
        return s.localPort
    }

    /** IPv4 addresses the iPhone could reach: Wi-Fi, hotspot, Bluetooth / USB tethering (not the mobile network). */
    private fun addresses(): List<Pair<String, String>> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
            .filter { !it.name.startsWith("rmnet") && !it.name.startsWith("ccmni") && !it.name.startsWith("tun") && !it.name.startsWith("dummy") }
            .flatMap { i -> i.inetAddresses.toList().filterIsInstance<Inet4Address>().map { i.name to it.hostAddress!! } }
            .sortedBy { if (it.first.startsWith("swlan") || it.first.startsWith("ap")) 0 else 1 }
    }.getOrDefault(emptyList())

    // MARK: HTTP

    private class Req(val method: String, val path: String, val q: Map<String, String>, val headers: Map<String, String>, val body: InputStream)

    private fun handle(sock: Socket) {
        sock.soTimeout = 30_000
        val input = BufferedInputStream(sock.getInputStream(), 64 * 1024)
        val out = sock.getOutputStream()
        val head = readHead(input) ?: return
        val lines = head.split("\r\n")
        val parts = lines.first().split(" ")
        if (parts.size < 2) return
        val (path, query) = parts[1].split("?", limit = 2).let { it[0] to it.getOrElse(1) { "" } }
        val q = query.split("&").filter { it.contains("=") }.associate {
            val (k, v) = it.split("=", limit = 2); URLDecoder.decode(k, "UTF-8") to URLDecoder.decode(v, "UTF-8")
        }
        val headers = lines.drop(1).mapNotNull { l -> l.indexOf(':').takeIf { it > 0 }?.let { l.substring(0, it).trim().lowercase() to l.substring(it + 1).trim() } }.toMap()
        val r = Req(parts[0], path, q, headers, input)
        if (path != "/ping" && (q["t"] ?: headers["x-token"]) != token) return send(out, 403, "text/plain", "forbidden".toByteArray())
        when (path) {
            "/ping" -> send(out, 200, "text/plain", "ok".toByteArray())
            "/list" -> send(out, 200, "application/json", list(q["kind"] ?: "image", q["offset"]?.toIntOrNull() ?: 0, q["limit"]?.toIntOrNull() ?: 60).toString().toByteArray())
            "/thumb" -> thumb(r, out)
            "/file" -> file(r, out)
            "/upload" -> if (r.method == "POST") upload(r, out) else send(out, 405, "text/plain", ByteArray(0))
            else -> send(out, 404, "text/plain", ByteArray(0))
        }
    }

    private fun readHead(input: InputStream): String? {
        val b = ByteArrayOutputStream()
        var last = 0
        while (true) {
            val c = input.read()
            if (c < 0) return null
            b.write(c)
            last = (last shl 8) or c
            if (last == 0x0d0a0d0a) break
            if (b.size() > 16 * 1024) return null
        }
        return String(b.toByteArray(), Charsets.UTF_8).trimEnd()
    }

    private fun send(out: OutputStream, code: Int, type: String, body: ByteArray) {
        out.write(header(code, type, body.size.toLong()).toByteArray()); out.write(body); out.flush()
    }

    private fun header(code: Int, type: String, length: Long, extra: String = "") =
        "HTTP/1.1 $code ${if (code == 200) "OK" else "Error"}\r\nContent-Type: $type\r\nContent-Length: $length\r\n${extra}Connection: close\r\n\r\n"

    // MARK: Listing

    private fun collection(kind: String): Uri = when (kind) {
        "video" -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        else -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
    }

    private fun list(kind: String, offset: Int, limit: Int): JSONArray {
        val arr = JSONArray()
        if (kind == "file") {
            val files = downloads().drop(offset).take(limit)
            for (f in files) arr.put(JSONObject().put("id", f.relativeTo(downloadDir()).path).put("name", f.name).put("size", f.length())
                .put("date", f.lastModified()).put("mime", mime(f.name)))
            return arr
        }
        val cols = mutableListOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED, MediaStore.MediaColumns.MIME_TYPE)
        if (kind == "video") cols += MediaStore.Video.VideoColumns.DURATION
        ctx.contentResolver.query(collection(kind), cols.toTypedArray(), null, null,
            "${MediaStore.MediaColumns.DATE_MODIFIED} DESC")?.use { c ->
            if (!c.moveToPosition(offset)) return arr
            var n = 0
            do {
                val o = JSONObject().put("id", c.getLong(0).toString()).put("name", c.getString(1) ?: "file")
                    .put("size", c.getLong(2)).put("date", c.getLong(3) * 1000).put("mime", c.getString(4) ?: "")
                if (kind == "video") o.put("dur", c.getLong(5))
                arr.put(o); n++
            } while (n < limit && c.moveToNext())
        }
        return arr
    }

    private fun downloadDir(): File = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)

    /** Files in Download and its folders (one level), newest first. Needs "All files access" (granted through adb). */
    private fun downloads(): List<File> {
        val root = downloadDir()
        val top = root.listFiles()?.toList() ?: emptyList()
        return (top.filter { it.isFile } + top.filter { it.isDirectory }.flatMap { d -> d.listFiles()?.filter { it.isFile } ?: emptyList() })
            .filter { !it.name.startsWith(".") }
            .sortedByDescending { it.lastModified() }
    }

    private fun safeDownload(id: String?): File? {
        if (id.isNullOrEmpty()) return null
        val root = downloadDir().canonicalFile
        val f = File(root, id).canonicalFile
        return f.takeIf { it.path.startsWith(root.path + File.separator) && it.isFile }
    }

    private fun mime(name: String) =
        android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"

    // MARK: Thumbnails and files

    private fun thumb(r: Req, out: OutputStream) {
        val kind = r.q["kind"] ?: "image"
        val bmp = runCatching {
            if (kind == "file") {
                val f = safeDownload(r.q["id"]) ?: return send(out, 404, "text/plain", ByteArray(0))
                if (Build.VERSION.SDK_INT >= 29) android.media.ThumbnailUtils.createImageThumbnail(f, Size(256, 256), null) else null
            } else {
                val uri = ContentUris.withAppendedId(collection(kind), r.q["id"]?.toLongOrNull() ?: -1)
                if (Build.VERSION.SDK_INT >= 29) ctx.contentResolver.loadThumbnail(uri, Size(256, 256), null) else null
            }
        }.getOrNull() ?: return send(out, 404, "text/plain", ByteArray(0))
        val b = ByteArrayOutputStream()
        bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, b)
        send(out, 200, "image/jpeg", b.toByteArray())
    }

    private fun file(r: Req, out: OutputStream) {
        val kind = r.q["kind"] ?: "image"
        val name: String; val type: String; val length: Long; val stream: InputStream
        if (kind == "file") {
            val f = safeDownload(r.q["id"]) ?: return send(out, 404, "text/plain", ByteArray(0))
            name = f.name; type = mime(f.name); length = f.length(); stream = f.inputStream()
        } else {
            val uri = ContentUris.withAppendedId(collection(kind), r.q["id"]?.toLongOrNull() ?: -1)
            var n = "file"; var t = "application/octet-stream"; var l = -1L
            ctx.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.MIME_TYPE, MediaStore.MediaColumns.SIZE), null, null, null)?.use {
                if (it.moveToFirst()) { n = it.getString(0) ?: n; t = it.getString(1) ?: t; l = it.getLong(2) }
            }
            val afd = ctx.contentResolver.openAssetFileDescriptor(uri, "r") ?: return send(out, 404, "text/plain", ByteArray(0))
            if (afd.length >= 0) l = afd.length
            name = n; type = t; length = l; stream = afd.createInputStream()
        }
        stream.use { s ->
            val disp = "Content-Disposition: attachment; filename*=UTF-8''${java.net.URLEncoder.encode(name, "UTF-8").replace("+", "%20")}\r\n"
            out.write(header(200, type, length, disp).toByteArray())
            s.copyTo(out, 256 * 1024)
            out.flush()
        }
    }

    // MARK: Upload

    private fun upload(r: Req, out: OutputStream) {
        val raw = (r.q["name"] ?: "file").replace("/", "_").replace("\\", "_").trim().ifEmpty { "file" }
        val length = r.headers["content-length"]?.toLongOrNull() ?: return send(out, 411, "text/plain", ByteArray(0))
        val type = mime(raw)
        val (coll, dir) = when {
            type.startsWith("image/") -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI to "${Environment.DIRECTORY_PICTURES}/Twin"
            type.startsWith("video/") -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI to "${Environment.DIRECTORY_MOVIES}/Twin"
            Build.VERSION.SDK_INT >= 29 -> MediaStore.Downloads.EXTERNAL_CONTENT_URI to "${Environment.DIRECTORY_DOWNLOADS}/Twin"
            else -> return send(out, 500, "text/plain", "old android".toByteArray())
        }
        val v = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, raw)
            put(MediaStore.MediaColumns.MIME_TYPE, type)
            if (Build.VERSION.SDK_INT >= 29) { put(MediaStore.MediaColumns.RELATIVE_PATH, dir); put(MediaStore.MediaColumns.IS_PENDING, 1) }
        }
        val uri = ctx.contentResolver.insert(coll, v) ?: return send(out, 500, "text/plain", "insert".toByteArray())
        try {
            ctx.contentResolver.openOutputStream(uri)!!.use { o ->
                val buf = ByteArray(256 * 1024)
                var left = length
                while (left > 0) {
                    val n = r.body.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n < 0) throw java.io.EOFException("cut at ${length - left} of $length")
                    o.write(buf, 0, n); left -= n
                }
            }
            if (Build.VERSION.SDK_INT >= 29) ctx.contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            Log.i(TAG, "received $raw ($length bytes)")
            send(out, 200, "application/json", JSONObject().put("ok", true).put("name", raw).toString().toByteArray())
        } catch (t: Throwable) {
            runCatching { ctx.contentResolver.delete(uri, null, null) }
            throw t
        }
    }

    companion object {
        const val ID = "x.tether.files"
        const val PORT = 47_391
        private const val TAG = "Files"
    }
}
