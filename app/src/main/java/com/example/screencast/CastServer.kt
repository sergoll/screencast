package com.example.screencast

import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD
import java.io.IOException
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors

/** HTTP (страница плеера) и WebSocket (кадры JPEG) на одном порту. Доступ только по токену ?t=... */
class CastServer(
    port: Int,
    private val token: String,
    private val playerHtml: String
) : NanoWSD(port) {

    private val clients = CopyOnWriteArraySet<Client>()
    private val pool = Executors.newCachedThreadPool()
    @Volatile private var lastFrame: ByteArray? = null
    @Volatile var paused = false          // захват экрана приостановлен
    @Volatile var screenHidden = false    // экран скрыт (пароли, список приложений, кнопка)
    @Volatile private var held: ByteArray? = null   // последний кадр, снятый во время скрытия (не отправляется)

    val hasClients: Boolean get() = clients.isNotEmpty()
    val clientCount: Int get() = clients.size

    override fun serve(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val t = session.parameters["t"]?.firstOrNull()
        if (token.isEmpty() || t != token) {
            return NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.FORBIDDEN, "text/plain", "Forbidden"
            )
        }
        return super.serve(session)
    }

    override fun serveHttp(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response =
        NanoHTTPD.newFixedLengthResponse(
            NanoHTTPD.Response.Status.OK, "text/html; charset=utf-8", playerHtml
        )

    override fun openWebSocket(handshake: NanoHTTPD.IHTTPSession): NanoWSD.WebSocket = Client(handshake)

    fun broadcast(jpeg: ByteArray) {
        if (screenHidden) return
        lastFrame = jpeg
        for (c in clients) push(c, jpeg)
    }

    fun hold(jpeg: ByteArray) { held = jpeg }

    /** Скрыть/показать экран на планшетах. При показе сначала «visible», затем актуальный кадр. */
    fun setHidden(h: Boolean) {
        screenHidden = h
        if (h) {
            lastFrame = null
            held = null
            broadcastText("hidden")
        } else {
            val f = held
            held = null
            lastFrame = f
            for (c in clients) pool.execute {
                try {
                    c.send("visible")
                    if (f != null) c.send(f)
                } catch (e: IOException) { clients.remove(c) }
            }
        }
    }

    fun broadcastText(msg: String) {
        for (c in clients) pool.execute {
            try { c.send(msg) } catch (e: IOException) { clients.remove(c) }
        }
    }

    private fun push(c: Client, data: ByteArray) {
        if (c.busy) return            // медленному планшету кадр пропускаем
        c.busy = true
        pool.execute {
            try {
                c.send(data)
            } catch (e: IOException) {
                clients.remove(c)
            } finally {
                c.busy = false
            }
        }
    }

    override fun stop() {
        clients.clear()
        pool.shutdownNow()
        super.stop()
    }

    inner class Client(handshake: NanoHTTPD.IHTTPSession) : NanoWSD.WebSocket(handshake) {
        @Volatile var busy = false

        override fun onOpen() {
            clients.add(this)
            if (screenHidden) pool.execute {
                try { send("hidden") } catch (e: IOException) { clients.remove(this) }
            } else lastFrame?.let { push(this, it) }   // новый планшет сразу получает последний кадр
            if (paused) pool.execute {
                try { send("paused") } catch (e: IOException) { clients.remove(this) }
            }
        }

        override fun onClose(
            code: NanoWSD.WebSocketFrame.CloseCode?, reason: String?, initiatedByRemote: Boolean
        ) { clients.remove(this) }

        override fun onMessage(message: NanoWSD.WebSocketFrame?) {}
        override fun onPong(pong: NanoWSD.WebSocketFrame?) {}
        override fun onException(exception: IOException?) { clients.remove(this) }
    }
}
