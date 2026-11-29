package com.example.invernaderopi

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.firebase.auth.FirebaseAuth
import kotlinx.coroutines.launch

class InvernaderoActivity : AppCompatActivity() {
    private val conexion: ConexionViewModel by viewModels()
    private val auth = FirebaseAuth.getInstance()
    private val permiso = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) elegirDispositivo() else aviso("Sin permiso Bluetooth no podemos conectar")
    }
    private fun aviso(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (auth.currentUser == null) { salir(); return }
        setContentView(R.layout.activity_invernadero)
        val vent = findViewById<Switch>(R.id.switchVentilador)
        val luz = findViewById<Switch>(R.id.switchLuz)
        val modo = findViewById<Switch>(R.id.switchModo)
        val conectar = findViewById<Button>(R.id.btnConectar)
        val umbral = findViewById<Button>(R.id.btnUmbral)
        val datos = findViewById<Button>(R.id.btnDatos)
        conectar.setOnClickListener {
            if (conexion.estado.value.listo || conexion.estado.value.ocupado) conexion.desconectar()
            else if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) permiso.launch(Manifest.permission.BLUETOOTH_CONNECT)
            else elegirDispositivo()
        }
        // OnClick no se dispara cuando la vista refleja una respuesta del ESP32.
        vent.setOnClickListener { val v = vent.isChecked; vent.isChecked = conexion.estado.value.vent; conexion.comando("VENT", if (v) 1 else 0) }
        luz.setOnClickListener { val v = luz.isChecked; luz.isChecked = conexion.estado.value.luz; conexion.comando("LUZ", if (v) 1 else 0) }
        modo.setOnClickListener { val v = modo.isChecked; modo.isChecked = conexion.estado.value.modo == "MANUAL"; conexion.comando("MODE", if (v) "MANUAL" else "AUTO") }
        datos.setOnClickListener { conexion.comando("GET_DATA") }
        umbral.setOnClickListener {
            val entrada = EditText(this).apply { inputType = InputType.TYPE_CLASS_NUMBER; setText(conexion.estado.value.umbral.toInt().toString()) }
            AlertDialog.Builder(this).setTitle("Umbral de temperatura (10–50 °C)").setView(entrada).setNegativeButton("Cancelar", null).setPositiveButton("Enviar") { _, _ ->
                val v = entrada.text.toString().toIntOrNull()
                if (v == null || v !in 10..50) aviso("Ingresa un entero entre 10 y 50") else conexion.comando("SET_UMBRAL", v)
            }.show()
        }
        findViewById<Button>(R.id.btnHistorial).setOnClickListener {
            runCatching { AlertDialog.Builder(this).setTitle("Últimas 25 mediciones").setMessage(conexion.historialTexto()).setPositiveButton("Cerrar", null).show() }.onFailure { aviso("Historial protegido no disponible") }
        }
        findViewById<Button>(R.id.btnFirebase).setOnClickListener {
            runCatching {
                val campo = EditText(this).apply { setText(conexion.urlFirebase()); hint = "URL HTTPS de Realtime Database" }
                AlertDialog.Builder(this).setTitle("Sincronización externa").setView(campo).setNegativeButton("Cancelar", null).setPositiveButton("Guardar") { _, _ ->
                    runCatching { conexion.configurarFirebase(campo.text.toString()) }
                        .onSuccess { aviso("Configuración guardada correctamente") }
                        .onFailure { aviso("Usa la URL HTTPS del proyecto InvernaderoPI") }
                }.show()
            }.onFailure { aviso("Almacenamiento protegido no disponible") }
        }
        findViewById<Button>(R.id.btnLogout).setOnClickListener { salir() }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    runCatching { conexion.sincronizar() }
                    kotlinx.coroutines.delay(15000)
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                conexion.estadoSync.collect { findViewById<TextView>(R.id.tvSync).text = it }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                conexion.estado.collect { e ->
                    findViewById<TextView>(R.id.tvConexion).text = e.mensaje
                    conectar.text = if (e.listo || e.ocupado) "Desconectar / cancelar" else "Conectar ESP32"
                    modo.isChecked = e.modo == "MANUAL"; vent.isChecked = e.vent; luz.isChecked = e.luz
                    val habilitado = e.listo && e.pendiente == null
                    modo.isEnabled = habilitado; vent.isEnabled = habilitado && modo.isChecked; luz.isEnabled = vent.isEnabled
                    datos.isEnabled = habilitado; umbral.isEnabled = habilitado
                    umbral.text = "Umbral: ${e.umbral.toInt()} °C"
                    findViewById<TextView>(R.id.tvTemperatura).text = "🌡️ Temperatura: ${e.temp?.let { "%.1f".format(it) } ?: "--"} °C"
                    findViewById<TextView>(R.id.tvHumedad).text = "💧 Humedad: ${e.hum?.let { "%.1f".format(it) } ?: "--"} %"
                    findViewById<TextView>(R.id.tvLuminosidad).text = "☀️ LDR: ${e.ldr ?: "--"} / 4095"
                    val alerta = findViewById<TextView>(R.id.tvAlerta)
                    alerta.visibility = if (e.listo && e.ldr != null && (e.temp == null || e.temp >= 30)) View.VISIBLE else View.GONE
                    alerta.text = if (e.temp == null) "Sensor DHT22 sin lectura válida" else "⚠️ Temperatura elevada"
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun elegirDispositivo() {
        try {
            val adapter = getSystemService(BluetoothManager::class.java)?.adapter
            if (adapter == null || !adapter.isEnabled) { aviso("Activa Bluetooth en los ajustes del teléfono"); return }
            val equipos = adapter.bondedDevices.filter { it.name == "Invernadero-ESP32" }.sortedBy { it.address }
            if (equipos.isEmpty()) { aviso("Empareja Invernadero-ESP32 en los ajustes Bluetooth primero"); return }
            AlertDialog.Builder(this).setTitle("Selecciona el ESP32 emparejado").setItems(equipos.map { "${it.name ?: "Sin nombre"} (${it.address})" }.toTypedArray()) { _, i ->
                val entrada = EditText(this).apply { inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD; isSaveEnabled = false }
                AlertDialog.Builder(this).setTitle("Clave privada del ESP32").setView(entrada).setNegativeButton("Cancelar", null).setPositiveButton("Conectar") { _, _ ->
                    val token = entrada.text.toString(); entrada.text.clear()
                    if (token.length !in 12..64) aviso("La clave debe tener 12–64 caracteres") else conexion.conectar(equipos[i], token)
                }.show()
            }.setNegativeButton("Cancelar", null).show()
        } catch (_: SecurityException) { aviso("Permiso Bluetooth no disponible") }
    }

    private fun salir() {
        conexion.desconectar(); auth.signOut()
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)); finish()
    }
}
