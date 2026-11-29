package com.example.invernaderopi

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.google.firebase.auth.FirebaseAuth

class MainActivity : AppCompatActivity() {

    private lateinit var auth: FirebaseAuth

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        auth = FirebaseAuth.getInstance()

        if (auth.currentUser != null) { revisarConsentimiento(); if (isFinishing) return }

        val etEmail = findViewById<EditText>(R.id.etEmail)
        val etPassword = findViewById<EditText>(R.id.etPassword)
        val btnLogin = findViewById<Button>(R.id.btnLogin)
        etPassword.isSaveEnabled = false

        // Disparar la solicitud de permisos al abrir la app
        // El permiso se pide al conectar, no al iniciar sesión.

        btnLogin.setOnClickListener {
            val email = etEmail.text.toString()
            val password = etPassword.text.toString()

            if (email.isNotEmpty() && password.isNotEmpty()) {
                auth.signInWithEmailAndPassword(email, password)
                    .addOnCompleteListener(this) { task ->
                        etPassword.text.clear()
                        if (task.isSuccessful) {
                            revisarConsentimiento()
                        } else {
                            Toast.makeText(baseContext, "Error: Verifica tus credenciales", Toast.LENGTH_SHORT).show()
                        }
                    }
            } else {
                Toast.makeText(this, "Por favor llena los campos", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun preferenciasSeguras() = EncryptedSharedPreferences.create(
        this, "datos_seguros", MasterKey.Builder(this).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM)

    private fun abrirPanel() {
        startActivity(Intent(this, InvernaderoActivity::class.java))
        finish()
    }

    private fun revisarConsentimiento() {
        val uid = auth.currentUser?.uid ?: return
        try {
            if (preferenciasSeguras().getBoolean("privacidad_v1_$uid", false)) abrirPanel()
            else mostrarPopUpLegal()
        } catch (_: Exception) {
            auth.signOut()
            Toast.makeText(this, "Almacenamiento protegido no disponible", Toast.LENGTH_LONG).show()
        }
    }

    private fun mostrarPopUpLegal() {
        val builder = AlertDialog.Builder(this)
        builder.setTitle("📜 Términos y Privacidad")
        builder.setMessage("Solicitamos tu autorización para tratar los datos necesarios para el funcionamiento del prototipo. La app usa tu cuenta Firebase y guarda mediciones cifradas en el dispositivo. Si configuras la sincronización, enviará las mediciones a Firebase bajo tu cuenta. ¿Aceptas?")
        builder.setCancelable(false)

        builder.setPositiveButton("Acepto") { dialog, _ ->
            dialog.dismiss()
            val user = auth.currentUser ?: return@setPositiveButton
            try {
                check(preferenciasSeguras().edit().putString("usuario_registrado", user.email.orEmpty())
                    .putBoolean("privacidad_v1_${user.uid}", true).commit())
                abrirPanel()
            } catch (_: Exception) {
                auth.signOut()
                Toast.makeText(this, "No se pudo guardar el consentimiento seguro", Toast.LENGTH_LONG).show()
            }
        }

        builder.setNegativeButton("Rechazo") { dialog, _ ->
            dialog.dismiss()
            auth.signOut()
            Toast.makeText(baseContext, "Debes aceptar para ingresar al panel", Toast.LENGTH_LONG).show()
        }

        builder.show()
    }
}