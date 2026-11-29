package com.example.invernaderopi

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.database.FirebaseDatabase
import org.json.JSONObject

// Historial acotado, cifrado y separado por UID. No elimina pendientes para hacer espacio.
class Historial(private val context: Context) {
    companion object { const val URL_PROYECTO = "https://invernaderopi-default-rtdb.firebaseio.com" }
    fun pendientes() = db.pendientes(uid)
    private fun internet(): Boolean {
        val cm = context.getSystemService(android.net.ConnectivityManager::class.java) ?: return false
        return cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
    }
    private val prefs = EncryptedSharedPreferences.create(context, "historial_seguro",
        MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM)
    private val uid = requireNotNull(FirebaseAuth.getInstance().currentUser).uid
    private val prefix = "$uid/"
    private var enviando = false
    private val db = MedicionesDb(context)
    init {
        db.migrar(uid) {
            prefs.all.entries.filter { it.key.startsWith(prefix) }
                .map { it.key.removePrefix(prefix) to JSONObject(it.value as String) }
                .sortedBy { it.second.getLong("receivedAt") }
        }
        // El origen solo se elimina tras confirmar la transacción SQLite.
        val antiguas = prefs.all.keys.filter { it.startsWith(prefix) }
        if (antiguas.isNotEmpty()) {
            val editor = prefs.edit(); antiguas.forEach { editor.remove(it) }; editor.commit()
        }
    }
    fun guardar(j: JSONObject): Boolean {
        if (FirebaseAuth.getInstance().currentUser?.uid != uid) return false
        val id = j.optString("id").takeIf { it.matches(Regex("[a-zA-Z0-9_-]{1,80}")) } ?: return false
        val dato = JSONObject().put("receivedAt", System.currentTimeMillis()).put("temp", j.getDouble("temp"))
            .put("hum", j.getDouble("hum")).put("ldr", j.getInt("ldr")).put("synced", false)
        return db.guardar(uid,id,dato)
    }
    fun resumen(): String = db.registros(uid).joinToString("\n\n") { (_, j) ->
        "${java.text.DateFormat.getDateTimeInstance().format(java.util.Date(j.getLong("receivedAt")))}\n${j.getDouble("temp")} °C · ${j.getDouble("hum")}% · LDR ${j.getInt("ldr")}\n${if(j.optBoolean("synced")) "Sincronizado" else "Pendiente"}"
    }.ifEmpty { "Sin mediciones reales guardadas." }
    fun sincronizar(url: String, resultado: (String) -> Unit = {}) {
        if (FirebaseAuth.getInstance().currentUser?.uid != uid) { resultado("Sesión no disponible"); return }
        if (url.isBlank()) { resultado("Firebase sin configurar"); return }
        if (url != URL_PROYECTO) { resultado("URL Firebase inválida"); return }
        if (!internet()) { resultado("Sin Internet · guardado local"); return }
        if (enviando) { resultado("Esperando confirmación de Firebase"); return }
        val pendiente = db.registros(uid, soloPendientes = true, limite = 1).firstOrNull() ?: run {
            resultado(if (db.registros(uid, limite = 1).isEmpty()) "Configurado · sin mediciones" else "Sin registros pendientes")
            return
        }
        val (key, j) = pendiente
        enviando = true
        resultado("Sincronizando…")
        try {
            FirebaseDatabase.getInstance(url).reference.child("mediciones").child(uid).child(key)
                .setValue(mapOf("receivedAt" to j.getLong("receivedAt"), "temp" to j.getDouble("temp"), "hum" to j.getDouble("hum"), "ldr" to j.getInt("ldr")))
                .addOnCompleteListener { task ->
                    enviando = false
                    if (task.isSuccessful && FirebaseAuth.getInstance().currentUser?.uid == uid) {
                        if (runCatching { db.confirmar(uid,key) }.getOrDefault(false)) sincronizar(url, resultado)
                        else resultado("Firebase recibió el dato; confirmación local pendiente")
                    } else resultado("Sincronización pendiente: revisa conexión y reglas")
                }
        } catch (_: Exception) { enviando = false; resultado("No se pudo iniciar sincronización") }
    }
    fun url() = prefs.getString("url_$uid", "").orEmpty()
    fun guardarUrl(url: String) {
        val limpia = url.trim().trimEnd('/')
        require(limpia == URL_PROYECTO) { "URL no corresponde al proyecto" }
        check(prefs.edit().putString("url_$uid", limpia).commit())
    }
}
