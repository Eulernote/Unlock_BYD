package com.euler.catalog

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import kotlin.concurrent.thread

/**
 * Modo Técnico — lado CELULAR (v187).
 * Servidor HTTP mínimo (sem dependência externa) que serve a coletânea baixada pelo TecSync
 * na rede local. O carro, com o Modo Técnico ligado, baixa daqui em vez do R2.
 *
 * Serve os MESMOS caminhos do worker (ex.: /catalog.json e /f/apps/YouTube.apk), então o rewrite
 * do carro (TecMode.rewrite) só troca o host; o caminho fica igual.
 */
object TecServer {

    @Volatile private var running = false
    @Volatile private var serverSocket: ServerSocket? = null

    /** Pasta onde a coletânea fica guardada no celular (armazenamento próprio do app, sem permissão). */
    fun baseDir(ctx: Context): File =
        File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "tec").apply { mkdirs() }

    fun isRunning(): Boolean = running

    fun start(ctx: Context) {
        if (running) return
        val app = ctx.applicationContext
        running = true
        thread(name = "tec-server") {
            try { serve(app) } catch (_: Throwable) {} finally { running = false }
        }
    }

    fun stop() {
        running = false
        try { serverSocket?.close() } catch (_: Throwable) {}
        serverSocket = null
    }

    private fun serve(ctx: Context) {
        val base = baseDir(ctx)
        val ss = ServerSocket(TecMode.PORT)
        ss.reuseAddress = true
        serverSocket = ss
        while (running) {
            val sock = try { ss.accept() } catch (e: Throwable) { if (running) continue else break }
            thread(name = "tec-conn") {
                try { handle(sock, base) } catch (_: Throwable) {} finally { try { sock.close() } catch (_: Throwable) {} }
            }
        }
        try { ss.close() } catch (_: Throwable) {}
    }

    private fun handle(sock: Socket, base: File) {
        sock.soTimeout = 20000
        val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
        val out = sock.getOutputStream()
        val requestLine = reader.readLine() ?: return
        // consome os cabeçalhos até a linha em branco
        while (true) { val l = reader.readLine() ?: break; if (l.isEmpty()) break }

        val parts = requestLine.split(' ')
        if (parts.size < 2) { status(out, 400, "Bad Request"); return }
        val method = parts[0].uppercase()
        if (method != "GET" && method != "HEAD") { status(out, 405, "Method Not Allowed"); return }

        var path = parts[1].substringBefore('?')
        path = try { URLDecoder.decode(path, "UTF-8") } catch (_: Throwable) { path }
        if (path == "/" || path == "/ping") { okText(out, method, "Upgrade Lab — Modo Tecnico OK"); return }

        // resolve o arquivo dentro da base, barrando travessia de diretório (../)
        val rel = path.trimStart('/')
        val file = File(base, rel)
        val baseCanon = base.canonicalPath
        val fileCanon = try { file.canonicalPath } catch (_: Throwable) { "" }
        if (!fileCanon.startsWith(baseCanon) || !file.exists() || !file.isFile) { status(out, 404, "Not Found"); return }

        val len = file.length()
        val ct = contentType(file.name)
        val head = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: $ct\r\n" +
            "Content-Length: $len\r\n" +
            "Accept-Ranges: none\r\n" +
            "Connection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.UTF_8))
        if (method == "HEAD") { out.flush(); return }
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) { val n = input.read(buf); if (n < 0) break; out.write(buf, 0, n) }
        }
        out.flush()
    }

    private fun status(out: OutputStream, code: Int, msg: String) {
        val body = msg.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $code $msg\r\nContent-Type: text/plain; charset=utf-8\r\n" +
            "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        try { out.write(head.toByteArray(Charsets.UTF_8)); out.write(body); out.flush() } catch (_: Throwable) {}
    }

    private fun okText(out: OutputStream, method: String, text: String) {
        val body = text.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 200 OK\r\nContent-Type: text/plain; charset=utf-8\r\n" +
            "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        try { out.write(head.toByteArray(Charsets.UTF_8)); if (method == "GET") out.write(body); out.flush() } catch (_: Throwable) {}
    }

    private fun contentType(name: String): String {
        val n = name.lowercase()
        return when {
            n.endsWith(".apk") -> "application/vnd.android.package-archive"
            n.endsWith(".json") -> "application/json; charset=utf-8"
            n.endsWith(".png") -> "image/png"
            n.endsWith(".webp") -> "image/webp"
            n.endsWith(".jpg") || n.endsWith(".jpeg") -> "image/jpeg"
            n.endsWith(".xapk") || n.endsWith(".zip") -> "application/zip"
            else -> "application/octet-stream"
        }
    }
}

/** Mantém o servidor vivo em primeiro plano enquanto o técnico serve os arquivos. */
class TecServerService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundSafe()
        TecServer.start(applicationContext)
        return START_STICKY
    }

    override fun onDestroy() {
        TecServer.stop()
        super.onDestroy()
    }

    private fun startForegroundSafe() {
        try {
            val ch = "tec_server"
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(NotificationChannel(ch, "Modo Técnico", NotificationManager.IMPORTANCE_MIN))
            }
            val n: Notification = (if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, ch) else @Suppress("DEPRECATION") Notification.Builder(this))
                .setContentTitle("Modo Técnico — servindo apps")
                .setContentText("Mantenha o hotspot ligado")
                .setSmallIcon(R.mipmap.ic_launcher)
                .build()
            if (Build.VERSION.SDK_INT >= 34) startForeground(71, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            else startForeground(71, n)
        } catch (_: Throwable) {}
    }

    companion object {
        fun start(ctx: Context) {
            val i = Intent(ctx, TecServerService::class.java)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }
        fun stop(ctx: Context) {
            try { ctx.stopService(Intent(ctx, TecServerService::class.java)) } catch (_: Throwable) {}
            TecServer.stop()
        }
    }
}
