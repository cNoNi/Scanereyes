package com.igorg.scanereyes.websocket

import android.util.Log
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Zarządza połączeniem WebSocket z serwerem skanera.
 *
 * Callbacki listenera są wywoływane z wątków OkHttp — odbiorca musi sam
 * przełączyć się na wątek UI.
 */
class WebSocketManager {

    interface Listener {
        fun onTakePhoto()
        fun onConnectionStatusChanged(isConnected: Boolean)
    }

    @Volatile
    var listener: Listener? = null

    @Volatile
    var isConnected: Boolean = false
        private set

    private val client = OkHttpClient.Builder()
        .pingInterval(10, TimeUnit.SECONDS)
        .build()

    private val scheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "ws-reconnect").apply { isDaemon = true }
    }

    // Wszystkie poniższe pola są chronione przez `lock`.
    private val lock = Any()
    private var webSocket: WebSocket? = null
    private var serverUrl: HttpUrl? = null
    private var isManualDisconnect = false
    private var isShutdown = false
    private var reconnectFuture: ScheduledFuture<*>? = null

    /**
     * Łączy się z serwerem pod podanym adresem IP / nazwą hosta.
     * Wywołanie z tym samym adresem przy aktywnym połączeniu nic nie robi.
     *
     * @return false, jeśli adres jest niepoprawny.
     */
    fun connect(host: String): Boolean {
        val url = buildUrl(host) ?: run {
            Log.e(TAG, "Niepoprawny adres serwera: '$host'")
            return false
        }
        synchronized(lock) {
            if (isShutdown) return false
            if (url == serverUrl && webSocket != null && !isManualDisconnect) return true
            serverUrl = url
            isManualDisconnect = false
            reconnectFuture?.cancel(false)
            reconnectFuture = null
            doConnectLocked()
        }
        return true
    }

    private fun doConnectLocked() {
        val url = serverUrl ?: return
        if (isManualDisconnect || isShutdown) return

        // Zamknięcie starego socketu — jego callbacki zostaną zignorowane,
        // bo nie będzie już bieżącym socketem.
        webSocket?.close(NORMAL_CLOSURE, "Reconnecting")
        setConnected(false)

        val request = try {
            Request.Builder().url(url).build()
        } catch (e: IllegalArgumentException) {
            Log.e(TAG, "Nie można zbudować żądania dla $url", e)
            return
        }

        webSocket = client.newWebSocket(request, object : WebSocketListener() {

            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!isCurrent(webSocket)) return
                Log.d(TAG, "Połączono z $url")
                setConnected(true)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!isCurrent(webSocket)) return
                when (text) {
                    MSG_TAKE_PHOTO -> listener?.onTakePhoto()
                    else -> Log.d(TAG, "Ignorowanie nieznanego komunikatu: $text")
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                if (!isCurrent(webSocket)) return
                Log.d(TAG, "Rozłączanie: $code / $reason")
                webSocket.close(NORMAL_CLOSURE, null)
                setConnected(false)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!isCurrent(webSocket)) return
                Log.d(TAG, "Połączenie zamknięte: $code / $reason")
                setConnected(false)
                scheduleReconnect()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!isCurrent(webSocket)) return
                Log.e(TAG, "Błąd WebSocket: ${t.message}")
                setConnected(false)
                scheduleReconnect()
            }
        })
    }

    private fun isCurrent(ws: WebSocket): Boolean = synchronized(lock) { ws === webSocket }

    private fun setConnected(connected: Boolean) {
        synchronized(lock) {
            if (isConnected == connected) return
            isConnected = connected
        }
        listener?.onConnectionStatusChanged(connected)
    }

    private fun scheduleReconnect() {
        synchronized(lock) {
            if (isManualDisconnect || isShutdown) return
            if (reconnectFuture?.isDone == false) return
            Log.d(TAG, "Zaplanowano ponowne połączenie za $RECONNECT_DELAY_SEC s")
            reconnectFuture = scheduler.schedule({
                synchronized(lock) {
                    Log.d(TAG, "Próba ponownego połączenia...")
                    doConnectLocked()
                }
            }, RECONNECT_DELAY_SEC, TimeUnit.SECONDS)
        }
    }

    fun send(message: String): Boolean {
        val ws = synchronized(lock) { webSocket } ?: return false
        return ws.send(message)
    }

    fun notifyPhotoTaken() {
        send(MSG_PHOTO_TAKEN)
    }

    fun notifyPhotoError() {
        send(MSG_PHOTO_ERROR)
    }

    fun disconnect() {
        synchronized(lock) {
            isManualDisconnect = true
            reconnectFuture?.cancel(false)
            reconnectFuture = null
            webSocket?.close(NORMAL_CLOSURE, "Disconnect requested")
            webSocket = null
        }
        setConnected(false)
    }

    /** Zamyka połączenie i zwalnia wątki. Po wywołaniu obiekt nie nadaje się do użycia. */
    fun shutdown() {
        disconnect()
        synchronized(lock) { isShutdown = true }
        listener = null
        scheduler.shutdownNow()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    companion object {
        private const val TAG = "WebSocketManager"
        private const val RECONNECT_DELAY_SEC = 3L
        private const val NORMAL_CLOSURE = 1000
        const val PORT = 8765

        const val MSG_TAKE_PHOTO = "take_photo"
        const val MSG_PHOTO_TAKEN = "photo_taken"
        const val MSG_PHOTO_ERROR = "photo_error"

        /** Buduje URL serwera; zwraca null, jeśli adres jest niepoprawny. */
        fun buildUrl(host: String): HttpUrl? {
            val trimmed = host.trim()
            if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() || it in "/:?#@" }) return null
            // OkHttp parsuje ws:// jako http:// — to oczekiwane zachowanie.
            return "http://$trimmed:$PORT/".toHttpUrlOrNull()
        }
    }
}
