package com.example.invernaderopi

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

// SQLite privado; el contenido de cada medición se cifra con una clave de Android Keystore.
internal class MedicionesDb(context: Context) : SQLiteOpenHelper(context.applicationContext, "mediciones.db", null, 1) {
    companion object {
        private const val ALIAS = "invernadero_mediciones_aes_v1"
        private val keyLock = Any()
    }
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE mediciones (uid TEXT NOT NULL, id TEXT NOT NULL, fecha INTEGER NOT NULL, synced INTEGER NOT NULL, iv BLOB NOT NULL, payload BLOB NOT NULL, PRIMARY KEY(uid,id))")
        db.execSQL("CREATE INDEX mediciones_orden ON mediciones(uid,synced,fecha)")
        db.execSQL("CREATE TABLE recibidos (uid TEXT NOT NULL,id TEXT NOT NULL,PRIMARY KEY(uid,id))")
        db.execSQL("CREATE TABLE migraciones (uid TEXT PRIMARY KEY NOT NULL)")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) { error("Migración de esquema no definida") }
    private fun clave(): SecretKey = synchronized(keyLock) {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey) ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build())
            generateKey()
        }
    }
    private fun aad(uid: String, id: String) = "$uid/$id".toByteArray(Charsets.UTF_8)
    private fun insertar(db: SQLiteDatabase, uid: String, id: String, dato: JSONObject): Boolean {
        if (db.rawQuery("SELECT 1 FROM recibidos WHERE uid=? AND id=?", arrayOf(uid,id)).use { it.moveToFirst() }) return true
        val cantidad = db.rawQuery("SELECT COUNT(*) FROM mediciones WHERE uid=?", arrayOf(uid)).use { it.moveToFirst(); it.getInt(0) }
        if (cantidad >= 500) {
            val viejo = db.rawQuery("SELECT id FROM mediciones WHERE uid=? AND synced=1 ORDER BY fecha,id LIMIT 1", arrayOf(uid)).use { if (it.moveToFirst()) it.getString(0) else null } ?: return false
            db.delete("mediciones", "uid=? AND id=?", arrayOf(uid,viejo))
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, clave()); cipher.updateAAD(aad(uid,id))
        val payload = cipher.doFinal(JSONObject().put("temp",dato.getDouble("temp")).put("hum",dato.getDouble("hum")).put("ldr",dato.getInt("ldr")).toString().toByteArray(Charsets.UTF_8))
        db.insertOrThrow("mediciones", null, ContentValues().apply {
            put("uid",uid); put("id",id); put("fecha",dato.getLong("receivedAt")); put("synced",if(dato.optBoolean("synced")) 1 else 0); put("iv",cipher.iv); put("payload",payload)
        })
        db.insertOrThrow("recibidos",null,ContentValues().apply { put("uid",uid); put("id",id) })
        return true
    }
    fun guardar(uid: String,id: String,dato: JSONObject): Boolean {
        val db = writableDatabase
        db.beginTransaction()
        try { val ok = insertar(db,uid,id,dato); if(ok) db.setTransactionSuccessful(); return ok }
        finally { db.endTransaction() }
    }
    // Migración atómica por usuario: si algo falla se conserva el origen y se reintenta.
    fun migrar(uid: String, leer: () -> List<Pair<String,JSONObject>>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (!db.rawQuery("SELECT 1 FROM migraciones WHERE uid=?",arrayOf(uid)).use { it.moveToFirst() }) {
                leer().forEach { (id,j) -> check(insertar(db,uid,id,j)) { "No hay espacio para migrar" } }
                db.insertOrThrow("migraciones",null,ContentValues().apply { put("uid",uid) })
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
    fun pendientes(uid: String): Int = readableDatabase.rawQuery("SELECT COUNT(*) FROM mediciones WHERE uid=? AND synced=0",arrayOf(uid)).use { it.moveToFirst(); it.getInt(0) }
    fun registros(uid: String, soloPendientes: Boolean = false, limite: Int = 25): List<Pair<String,JSONObject>> {
        val filtro = if(soloPendientes) " AND synced=0" else ""
        val orden = if(soloPendientes) "fecha ASC,id ASC" else "fecha DESC,id DESC"
        return readableDatabase.rawQuery("SELECT id,fecha,synced,iv,payload FROM mediciones WHERE uid=?$filtro ORDER BY $orden LIMIT ?",arrayOf(uid,limite.toString())).use { c ->
            val lista = mutableListOf<Pair<String,JSONObject>>()
            while(c.moveToNext()) {
                val id = c.getString(0)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE,clave(),GCMParameterSpec(128,c.getBlob(3))); cipher.updateAAD(aad(uid,id))
                val j = JSONObject(String(cipher.doFinal(c.getBlob(4)),Charsets.UTF_8)).put("receivedAt",c.getLong(1)).put("synced",c.getInt(2)==1)
                lista.add(id to j)
            }
            lista
        }
    }
    fun confirmar(uid: String,id: String): Boolean = writableDatabase.update("mediciones",ContentValues().apply { put("synced",1) },"uid=? AND id=?",arrayOf(uid,id)) == 1
}
