package com.igorg.scanereyes

import androidx.lifecycle.ViewModel
import com.igorg.scanereyes.websocket.WebSocketManager

/**
 * Przechowuje połączenie WebSocket i licznik zdjęć tak, by przetrwały
 * odtworzenie Activity (np. obrót ekranu).
 */
class ScannerViewModel : ViewModel() {

    val ws = WebSocketManager()

    var photoCount: Int = 0

    override fun onCleared() {
        ws.shutdown()
    }
}
