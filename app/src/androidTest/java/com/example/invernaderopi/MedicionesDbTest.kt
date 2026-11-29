package com.example.invernaderopi

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class MedicionesDbTest {
    @Test fun persistenciaDeduplicacionYConfirmacion() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val uid = "test-" + UUID.randomUUID()
        val dato = JSONObject().put("receivedAt",12345L).put("temp",24.4).put("hum",52.3).put("ldr",100).put("synced",false)
        MedicionesDb(ctx).use { db ->
            assertTrue(db.guardar(uid,"abc",dato))
            assertTrue(db.guardar(uid,"abc",dato))
            assertEquals(1,db.pendientes(uid))
            assertEquals(0,db.pendientes(uid+"otro"))
        }
        MedicionesDb(ctx).use { db ->
            val registro = db.registros(uid).single()
            assertEquals("abc",registro.first)
            assertEquals(24.4,registro.second.getDouble("temp"),0.001)
            assertEquals(12345L,registro.second.getLong("receivedAt"))
            assertTrue(db.confirmar(uid,"abc"))
            assertEquals(0,db.pendientes(uid))
        }
    }
}
