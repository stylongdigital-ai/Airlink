package com.exemplo.wifiduplo

import android.app.*
import android.content.Intent
import android.net.wifi.p2p.WifiP2pManager
import android.os.*
import java.io.InputStream
import java.net.*
import java.util.concurrent.Executors
import kotlin.concurrent.thread

private const val HOST = "192.168.49.1" // endereço padrão do dono do grupo Wi-Fi Direct
private const val PORT = 8282

class ProxyService : Service() {
    companion object { @Volatile var status = "Desligado"
        val devices = java.util.concurrent.ConcurrentHashMap<String, Long>()
        val names = java.util.concurrent.ConcurrentHashMap<String, String>() }

    private val handler = Handler(Looper.getMainLooper())
    private val pool = Executors.newCachedThreadPool()
    private var server: ServerSocket? = null
    private var manager: WifiP2pManager? = null
    private var channel: WifiP2pManager.Channel? = null
    private var started = false
    @Volatile private var alive = true

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        if (started) return START_NOT_STICKY
        started = true
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("p", "Compartilhamento", NotificationManager.IMPORTANCE_LOW))
        startForeground(1, Notification.Builder(this, "p")
            .setContentTitle("Airlink ativo")
            .setSmallIcon(android.R.drawable.stat_sys_upload).build())
        status = "Criando a rede..."
        manager = getSystemService(WifiP2pManager::class.java)
        channel = manager?.initialize(this, mainLooper, null)
        val c = channel
        if (c == null) { status = "Este aparelho não tem Wi-Fi Direct."; return START_NOT_STICKY }
        // remove um grupo antigo antes de criar outro
        manager?.removeGroup(c, object : WifiP2pManager.ActionListener {
            override fun onSuccess() = create()
            override fun onFailure(r: Int) = create()
        })
        return START_NOT_STICKY
    }

    private fun create() {
        if (!alive) return
        try {
            manager?.createGroup(channel, object : WifiP2pManager.ActionListener {
                override fun onSuccess() { handler.postDelayed({ readGroup(10) }, 1000) }
                override fun onFailure(r: Int) {
                    status = "Falha ao criar a rede (código $r). Confira se o Wi-Fi está ligado e o hotspot desligado."
                }
            })
        } catch (e: SecurityException) { status = "Falta permissão." }
    }

    private fun readGroup(tries: Int) {
        if (!alive) return
        try {
            manager?.requestGroupInfo(channel) { g ->
                if (!alive) return@requestGroupInfo
                if (g == null) {
                    if (tries > 0) handler.postDelayed({ readGroup(tries - 1) }, 1000)
                    else status = "Não consegui ler a rede. No Android 12 ou anterior, ligue a Localização."
                } else {
                    status = "LIGADO\n\nNome da rede: ${g.networkName}\nSenha: ${g.passphrase}\n\n" +
                        "No outro aparelho, conecte nessa rede e configure o proxy manual:\n" +
                        "Servidor: $HOST\nPorta: $PORT\n\nPara mostrar o nome, abra no outro aparelho:\nhttp://$HOST:$PORT"
                    serve()
                }
            }
        } catch (e: SecurityException) { status = "Falta permissão." }
    }

    private fun serve() = thread {
        try {
            val s = ServerSocket()
            s.reuseAddress = true
            // só escuta na rede criada, não no Wi-Fi de casa
            s.bind(InetSocketAddress(HOST, PORT))
            server = s
            if (!alive) s.close()
            while (alive) { val c = s.accept(); c.inetAddress.hostAddress?.let { devices[it] = System.currentTimeMillis() }; pool.execute { handle(c) } }
        } catch (e: Exception) { if (alive) status = "Erro no proxy: ${e.message}" }
    }

    private fun readHeader(input: InputStream): String? {
        val sb = StringBuilder()
        while (sb.length < 16384) {
            val b = input.read()
            if (b < 0) return null
            sb.append(b.toChar())
            if (sb.endsWith("\r\n\r\n")) return sb.toString()
        }
        return null
    }

    private fun handle(client: Socket) {
        val remote = Socket()
        try {
            client.soTimeout = 120_000
            val header = readHeader(client.getInputStream()) ?: return
            val lines = header.trimEnd().split("\r\n")
            val (method, target, version) = lines[0].split(" ")
            val tunnel = method == "CONNECT"
            val ip = client.inetAddress.hostAddress ?: return
            // alguns apps informam o modelo do aparelho no User-Agent
            Regex("Android [^;)]+; ([^;)]+?) Build/").find(header)?.let { names.putIfAbsent(ip, it.groupValues[1]) }
            val own = "http://$HOST:$PORT"
            if (!tunnel && (target.startsWith("/") || target.startsWith(own))) {
                namePage(client, ip, target.removePrefix(own))
                return
            }
            val uri = URI(if (tunnel) "http://$target" else target)
            val address = InetAddress.getByName(uri.host)
            if (address.isLoopbackAddress || address.isAnyLocalAddress) return
            val port = if (uri.port > 0) uri.port else 80
            remote.connect(InetSocketAddress(address, port), 15_000)
            remote.soTimeout = 120_000
            if (tunnel) {
                client.getOutputStream().write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
            } else {
                val path = (uri.rawPath.ifEmpty { "/" }) + (uri.rawQuery?.let { "?$it" } ?: "")
                val rest = lines.drop(1).filterNot {
                    it.startsWith("Proxy-", true) || it.startsWith("Connection:", true)
                }
                val request = (listOf("$method $path $version") + rest + "Connection: close")
                    .joinToString("\r\n") + "\r\n\r\n"
                remote.getOutputStream().write(request.toByteArray(Charsets.ISO_8859_1))
            }
            pool.execute { pipe(client, remote) }
            pipe(remote, client)
        } catch (_: Exception) {
        } finally {
            client.close(); remote.close()
        }
    }

    private fun namePage(client: Socket, ip: String, path: String) {
        val name = if (path.startsWith("/?n=")) URLDecoder.decode(path.substring(4), "UTF-8").trim().take(30) else ""
        if (name.isNotEmpty()) names[ip] = name
        val body = "<meta charset=utf-8><meta name=viewport content='width=device-width'>" +
            if (name.isNotEmpty()) "<h2>Nome guardado.</h2>"
            else "<h2>Nome deste aparelho</h2><form action='http://$HOST:$PORT/'><input name=n maxlength=30 required><button>Guardar</button></form>"
        val bytes = body.toByteArray()
        client.getOutputStream().apply {
            write("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
            write(bytes); flush()
        }
    }

    private fun pipe(from: Socket, to: Socket) {
        try {
            from.getInputStream().copyTo(to.getOutputStream())
            to.shutdownOutput()
        } catch (_: Exception) { from.close(); to.close() }
    }

    override fun onDestroy() {
        alive = false
        devices.clear()
        names.clear()
        handler.removeCallbacksAndMessages(null)
        server?.close()
        pool.shutdownNow()
        channel?.let { manager?.removeGroup(it, null) }
        status = "Desligado"
    }
}
