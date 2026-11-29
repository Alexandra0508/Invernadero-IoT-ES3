package com.example.invernaderopi

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.UUID

 data class EstadoIoT(
    val mensaje: String = "Sin conexión · estación Android",
    val listo: Boolean = false, val ocupado: Boolean = false,
    val modo: String = "AUTO", val vent: Boolean = false, val luz: Boolean = false,
    val temp: Double? = null, val hum: Double? = null, val ldr: Int? = null,
    val umbral: Double = 28.0, val pendiente: String? = null
)

@SuppressLint("MissingPermission") // La actividad comprueba BLUETOOTH_CONNECT antes de conectar.
class ConexionViewModel(application: android.app.Application) : androidx.lifecycle.AndroidViewModel(application) {
    private val historial by lazy { Historial(application) }
    fun historialTexto() = historial.resumen()
    fun urlFirebase() = historial.url()
    private val syncMutable = MutableStateFlow("Firebase · verificando configuración")
    val estadoSync = syncMutable.asStateFlow()
    fun configurarFirebase(url: String) { historial.guardarUrl(url); sincronizar() }
    fun sincronizar() {
        runCatching {
            historial.sincronizar(historial.url()) { mensaje ->
                syncMutable.value = "$mensaje · ${historial.pendientes()} pendientes"
            }
        }.onFailure { syncMutable.value = "Historial protegido no disponible" }
    }
    private val mutable = MutableStateFlow(EstadoIoT())
    val estado = mutable.asStateFlow()
    private val uuid = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    @Volatile private var socket: BluetoothSocket? = null
    private var trabajo: Job? = null
    private var generacion = 0
    private val escritura = Mutex()
    private var ultimoRx = 0L
    private var inicioPendiente = 0L

    fun desconectar() {
        generacion++
        trabajo?.cancel()
        trabajo = null
        cerrar(socket)
        socket = null
        mutable.value = EstadoIoT()
    }

    private fun cerrar(s: BluetoothSocket?) { runCatching { s?.close() } }

    fun conectar(dispositivo: BluetoothDevice, token: String) {
        desconectar()
        val g = generacion
        trabajo = viewModelScope.launch {
            var espera = 1000L
            while (isActive && g == generacion) {
                mutable.value = EstadoIoT("Conectando con ESP32…", ocupado = true)
                var s: BluetoothSocket? = null
                var rechazo = false
                try {
                    s = dispositivo.createRfcommSocketToServiceRecord(uuid)
                    val actual = s
                    socket = actual
                    coroutineScope {
                        // Cerrar el socket interrumpe connect/read bloqueantes.
                        val limite = launch { delay(12000); cerrar(actual) }
                        try { withContext(Dispatchers.IO) { actual.connect() } } finally { limite.cancel() }
                        ultimoRx = SystemClock.elapsedRealtime()
                        mutable.value = EstadoIoT("Autenticando…", ocupado = true)
                        val vigilancia = launch {
                            while (isActive) {
                                delay(1000)
                                val ahora = SystemClock.elapsedRealtime()
                                if (ahora - ultimoRx > 10000 || (mutable.value.pendiente != null && ahora - inicioPendiente > 8000)) {
                                    cerrar(actual); break
                                }
                            }
                        }
                        val latidos = launch {
                            while (isActive) {
                                delay(4000)
                                if (mutable.value.listo) enviar(actual, JSONObject().put("type", "CMD").put("cmd", "PING"))
                            }
                        }
                        try {
                            enviar(actual, JSONObject().put("type", "CMD").put("cmd", "AUTH").put("token", token))
                            val input = actual.inputStream
                            val trama = ByteArrayOutputStream()
                            var descartar = false
                            val buffer = ByteArray(256)
                            while (isActive) {
                                val n = withContext(Dispatchers.IO) { input.read(buffer) }
                                if (n < 0) throw IOException("EOF")
                                for (i in 0 until n) {
                                    val b = buffer[i].toInt() and 255
                                    if (b == 10) {
                                        if (!descartar && trama.size() > 0) {
                                            val j = runCatching { JSONObject(trama.toString("UTF-8")) }.getOrNull()
                                            if (j != null && g == generacion) {
                                                if (j.optString("type") == "ERR" && j.optString("code") == "UNAUTHORIZED" && j.optString("cmd") == "AUTH") {
                                                    rechazo = true; throw IOException("Clave rechazada")
                                                }
                                                if (procesar(j)) { ultimoRx = SystemClock.elapsedRealtime(); if (mutable.value.listo) espera = 1000L }
                                            }
                                        }
                                        trama.reset(); descartar = false
                                    } else if (b != 13 && !descartar) {
                                        if (trama.size() >= 512) { trama.reset(); descartar = true } else trama.write(b)
                                    }
                                }
                            }
                        } finally { vigilancia.cancel(); latidos.cancel(); cerrar(actual) }
                    }
                } catch (e: CancellationException) { throw e }
                catch (_: SecurityException) {
                    if (g == generacion) mutable.value = EstadoIoT("Permiso Bluetooth denegado. Vuelve a conectar.")
                    break
                } catch (_: Exception) {
                    if (g != generacion) break
                    if (rechazo) { mutable.value = EstadoIoT("Clave incorrecta o ESP32 sin configurar"); break }
                    mutable.value = EstadoIoT("Conexión perdida. Reintentando en ${espera / 1000} s…", ocupado = true)
                } finally { cerrar(s); if (socket === s) socket = null }
                delay(espera)
                espera = (espera * 2).coerceAtMost(15000L)
            }
        }
    }

    private suspend fun enviar(s: BluetoothSocket, j: JSONObject) = escritura.withLock {
        withContext(Dispatchers.IO) {
            s.outputStream.write((j.toString() + "\n").toByteArray(Charsets.UTF_8))
            s.outputStream.flush()
        }
    }

    fun comando(cmd: String, valor: Any? = null) {
        val s = socket ?: return
        val anterior = mutable.value
        if (!anterior.listo || anterior.pendiente != null) return
        inicioPendiente = SystemClock.elapsedRealtime()
        mutable.value = anterior.copy(pendiente = cmd, mensaje = "Esperando confirmación: $cmd")
        viewModelScope.launch {
            try {
                val j = JSONObject().put("type", "CMD").put("cmd", cmd)
                if (valor != null) j.put("value", valor)
                enviar(s, j)
            } catch (e: CancellationException) { throw e } catch (_: Exception) { cerrar(s) }
        }
    }

    private suspend fun procesar(j: JSONObject): Boolean {
        val e = mutable.value
        val tipo = j.optString("type")
        val cmd = j.optString("cmd")
        if (tipo == "HISTORY") {
            if (!e.listo) return false
            val id = j.optString("id")
            val t = (j.opt("temp") as? Number)?.toDouble() ?: return false
            val h = (j.opt("hum") as? Number)?.toDouble() ?: return false
            val l = (j.opt("ldr") as? Number)?.toDouble() ?: return false
            if (!id.matches(Regex("[0-9a-f]{8}-[0-9a-f]{8}")) || t !in -40.0..80.0 || h !in 0.0..100.0 || l !in 0.0..4095.0 || l % 1 != 0.0) return false
            val guardado = withContext(Dispatchers.IO) { runCatching { historial.guardar(j) }.getOrDefault(false) }
            if (guardado) {
                val s = socket ?: return false
                enviar(s, JSONObject().put("type", "CMD").put("cmd", "HISTORY_ACK").put("id", id))
                runCatching { sincronizar() }
            } else mutable.value = mutable.value.copy(mensaje = "Historial lleno o no disponible")
            return true
        }
        if (tipo == "ERR") {
            if (j.optString("code") == "SESSION_TIMEOUT" || j.optString("code") == "UNAUTHORIZED") cerrar(socket)
            mutable.value = e.copy(mensaje = "ESP32: ${j.optString("code")}", pendiente = if (cmd == e.pendiente) null else e.pendiente)
            return true
        }
        if (tipo != "ACK" && tipo != "DATA") return false
        if (!e.listo && !(tipo == "ACK" && cmd == "AUTH")) return false
        val modo = j.optString("mode")
        val vent = j.opt("vent") as? Boolean ?: return false
        val luz = j.opt("light") as? Boolean ?: return false
        val umbral = (j.opt("threshold") as? Number)?.toDouble() ?: return false
        if (modo !in listOf("AUTO", "MANUAL") || !umbral.isFinite() || umbral !in 10.0..50.0) return false
        var nuevo = e.copy(listo = true, ocupado = false, modo = modo, vent = vent, luz = luz, umbral = umbral)
        if (tipo == "DATA") {
            val ldr = (j.opt("ldr") as? Number)?.toDouble() ?: return false
            if (!ldr.isFinite() || ldr !in 0.0..4095.0 || ldr % 1 != 0.0) return false
            val ok = j.opt("sensor_ok") as? Boolean ?: return false
            val t = (j.opt("temp") as? Number)?.toDouble()
            val h = (j.opt("hum") as? Number)?.toDouble()
            if (ok && (t == null || h == null || !t.isFinite() || !h.isFinite() || t !in -40.0..80.0 || h !in 0.0..100.0)) return false
            nuevo = nuevo.copy(temp = if (ok) t else null, hum = if (ok) h else null, ldr = ldr.toInt())
        }
        if (tipo == "ACK" && cmd == e.pendiente) nuevo = nuevo.copy(pendiente = null, mensaje = "Confirmado: $cmd")
        if (cmd == "AUTH" && tipo == "ACK") nuevo = nuevo.copy(mensaje = "ESP32 conectado y autorizado")
        mutable.value = nuevo
        return true
    }

    override fun onCleared() { desconectar(); super.onCleared() }
}
