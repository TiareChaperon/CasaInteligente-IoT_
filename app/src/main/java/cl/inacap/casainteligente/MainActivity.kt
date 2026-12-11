package cl.inacap.casainteligente

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.database.DataSnapshot
import com.google.firebase.database.DatabaseError
import com.google.firebase.database.DatabaseException
import com.google.firebase.database.FirebaseDatabase
import com.google.firebase.database.ValueEventListener
import android.util.Base64
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import com.google.firebase.database.ServerValue
import kotlinx.coroutines.delay
import androidx.compose.foundation.lazy.LazyColumn

private const val DATABASE_URL =
    "https://casainteligente-276cb-default-rtdb.firebaseio.com"

private const val MAX_INTENTOS = 3

// =====================================================
// AES-256-GCM
// =====================================================

data class MensajeAES(
    val iv: String,
    val datos: String,
    val tag: String
)
data class UsuarioListado(
    val uid: String,
    val nombre: String,
    val correo: String,
    val rol: String
)

fun cifrarAES256GCM(
    texto: String,
    clave: ByteArray
): MensajeAES {

    require(clave.size == 32) {
        "La clave AES-256 debe contener exactamente 32 bytes"
    }

    // IV recomendado para GCM: 12 bytes
    val iv = ByteArray(12)

    SecureRandom().nextBytes(iv)

    val cipher =
        Cipher.getInstance(
            "AES/GCM/NoPadding"
        )

    val secretKey =
        SecretKeySpec(
            clave,
            "AES"
        )

    val spec =
        GCMParameterSpec(
            128,
            iv
        )

    cipher.init(
        Cipher.ENCRYPT_MODE,
        secretKey,
        spec
    )

    /*
     * Android devuelve:
     *
     * [DATOS CIFRADOS][TAG 16 BYTES]
     */
    val resultado =
        cipher.doFinal(
            texto.toByteArray(
                Charsets.UTF_8
            )
        )

    val largoTag = 16

    val datosCifrados =
        resultado.copyOfRange(
            0,
            resultado.size - largoTag
        )

    val tag =
        resultado.copyOfRange(
            resultado.size - largoTag,
            resultado.size
        )

    return MensajeAES(
        iv = Base64.encodeToString(
            iv,
            Base64.NO_WRAP
        ),

        datos = Base64.encodeToString(
            datosCifrados,
            Base64.NO_WRAP
        ),

        tag = Base64.encodeToString(
            tag,
            Base64.NO_WRAP
        )
    )
}

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val pruebaAES =
            cifrarAES256GCM(
                "LUZ_ON",
                AesSecrets.keyBytes
            )

        Log.d(
            "AES_TEST",
            "IV: ${pruebaAES.iv}"
        )

        Log.d(
            "AES_TEST",
            "DATOS: ${pruebaAES.datos}"
        )

        Log.d(
            "AES_TEST",
            "TAG: ${pruebaAES.tag}"
        )

        Log.d(
            "AES_TEST",
            "Clave AES: ${AesSecrets.keyBytes.size * 8} bits"
        )

        // =====================================================
// PRUEBA HMAC-SHA256
// =====================================================

        val datoOriginal = "CONFIGURACION_CASA_IOT"

        val hmac =
            HmacSecurity.generarHmacSha256(
                datoOriginal
            )

        val integridadCorrecta =
            HmacSecurity.verificarHmacSha256(
                datoOriginal,
                hmac
            )

        val datoAlterado =
            "CONFIGURACION_CASA_IOT_MODIFICADA"

        val alteracionAceptada =
            HmacSecurity.verificarHmacSha256(
                datoAlterado,
                hmac
            )

        Log.d(
            "HMAC_TEST",
            "Dato original: $datoOriginal"
        )

        Log.d(
            "HMAC_TEST",
            "HMAC-SHA256: $hmac"
        )

        Log.d(
            "HMAC_TEST",
            "Integridad dato original: " +
                    if (integridadCorrecta) "OK" else "ERROR"
        )

        Log.d(
            "HMAC_TEST",
            "Dato alterado: " +
                    if (!alteracionAceptada) "RECHAZADO" else "ACEPTADO"
        )

        // Activa almacenamiento local de Firebase para trabajar sin conexión.
        // Las escrituras pendientes se sincronizan cuando vuelve Internet.
        val firebaseDatabase = FirebaseDatabase.getInstance(DATABASE_URL)

        try {
            firebaseDatabase.setPersistenceEnabled(true)
        } catch (e: DatabaseException) {
            Log.d("CASA_IOT", "Persistencia Firebase ya configurada")
        }

        firebaseDatabase.getReference("sensores").keepSynced(true)
        firebaseDatabase.getReference("actuadores").keepSynced(true)
        firebaseDatabase.getReference("dispositivos/esp32").keepSynced(true)

        setContent {
            MaterialTheme {
                CasaInteligenteApp()
            }
        }
    }
}

@Composable
fun CasaInteligenteApp() {

    val context = LocalContext.current

    var pantalla by rememberSaveable { mutableStateOf("login") }
    var rolActual by rememberSaveable { mutableStateOf("") }

    val database = remember {
        FirebaseDatabase.getInstance(DATABASE_URL).reference
    }

    // Datos reales que serán publicados por la ESP32.
    var temperatura by rememberSaveable { mutableStateOf<Float?>(null) }
    var iluminacion by rememberSaveable { mutableStateOf<Float?>(null) }
    var movimiento by rememberSaveable { mutableStateOf<Boolean?>(null) }

    // Estado real de los actuadores.
    var luz by rememberSaveable { mutableStateOf(false) }
    var ventilador by rememberSaveable { mutableStateOf(false) }
    var alarma by rememberSaveable { mutableStateOf(false) }
    var alarmaHabilitada by rememberSaveable {
        mutableStateOf(false)
    }

    // Solo permite un comando manual a la vez.
// Pair = nombre del actuador + estado esperado.
    var comandoPendiente by remember {
        mutableStateOf<Pair<String, Boolean>?>(null)
    }

    LaunchedEffect(comandoPendiente) {

        val pendienteInicial =
            comandoPendiente
                ?: return@LaunchedEffect

        // Máximo 3 segundos esperando confirmación.
        delay(3000)

        // Si sigue siendo exactamente el mismo comando,
        // liberamos el control para que no quede bloqueado.
        if (
            comandoPendiente ==
            pendienteInicial
        ) {

            Log.w(
                "CASA_IOT",
                "Timeout esperando confirmación ESP32: $pendienteInicial"
            )

            comandoPendiente = null
        }
    }

    // Modo de funcionamiento del sistema.
    var modoAutomatico by rememberSaveable { mutableStateOf(true) }

    // Estado real de conectividad.
    var wifiConectado by rememberSaveable { mutableStateOf(false) }
    var firebaseConectado by rememberSaveable { mutableStateOf(false) }
    var esp32Conectado by rememberSaveable { mutableStateOf(false) }

    // Comprueba si el teléfono está usando Wi-Fi.
    DisposableEffect(Unit) {

        val connectivityManager =
            context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

        val mainHandler = Handler(Looper.getMainLooper())

        fun actualizarWifi() {
            val network = connectivityManager.activeNetwork
            val capabilities = connectivityManager.getNetworkCapabilities(network)

            wifiConectado =
                capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }

        val networkCallback = object : ConnectivityManager.NetworkCallback() {

            override fun onAvailable(network: Network) {
                mainHandler.post { actualizarWifi() }
            }

            override fun onLost(network: Network) {
                mainHandler.post { actualizarWifi() }
            }

            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: NetworkCapabilities
            ) {
                mainHandler.post { actualizarWifi() }
            }
        }

        actualizarWifi()
        connectivityManager.registerDefaultNetworkCallback(networkCallback)

        onDispose {
            try {
                connectivityManager.unregisterNetworkCallback(networkCallback)
            } catch (_: Exception) {
            }
        }
    }

    // Estado real de la conexión Android <-> Firebase.
    DisposableEffect(rolActual) {

        if (rolActual.isBlank()) {
            firebaseConectado = false
            return@DisposableEffect onDispose { }
        }

        val referenciaConexion =
            FirebaseDatabase.getInstance(DATABASE_URL)
                .getReference(".info/connected")

        val listener = object : ValueEventListener {

            override fun onDataChange(snapshot: DataSnapshot) {
                firebaseConectado =
                    snapshot.getValue(Boolean::class.java) == true

                Log.d("CASA_IOT", "Firebase conectado: $firebaseConectado")
            }

            override fun onCancelled(error: DatabaseError) {
                firebaseConectado = false
                Log.e(
                    "CASA_IOT",
                    "Error al consultar conexión Firebase: ${error.message}"
                )
            }
        }

        referenciaConexion.addValueEventListener(listener)

        onDispose {
            referenciaConexion.removeEventListener(listener)
        }
    }

    // Estado real que publicará la ESP32 en Firebase.
    DisposableEffect(rolActual) {

        if (rolActual.isBlank()) {
            esp32Conectado = false
            return@DisposableEffect onDispose { }
        }

        val referenciaEsp32 =
            database.child("dispositivos")
                .child("esp32")
                .child("conectado")

        val listener = object : ValueEventListener {

            override fun onDataChange(snapshot: DataSnapshot) {
                esp32Conectado =
                    snapshot.getValue(Boolean::class.java) == true

                Log.d(
                    "CASA_IOT",
                    "Estado ESP32: ${if (esp32Conectado) "CONECTADO" else "DESCONECTADO"}"
                )
            }

            override fun onCancelled(error: DatabaseError) {
                esp32Conectado = false
                Log.e(
                    "CASA_IOT",
                    "Error al consultar estado ESP32: ${error.message}"
                )
            }
        }

        referenciaEsp32.addValueEventListener(listener)

        onDispose {
            referenciaEsp32.removeEventListener(listener)
        }
    }

    // Recibe telemetría real desde la ESP32 a través de Firebase.
    DisposableEffect(rolActual) {

        if (rolActual.isBlank()) return@DisposableEffect onDispose { }

        val referenciaSensores = database.child("sensores")

        val listener = object : ValueEventListener {

            override fun onDataChange(snapshot: DataSnapshot) {

                (snapshot.child("temperatura").value as? Number)
                    ?.let { temperatura = it.toFloat() }

                (snapshot.child("iluminacion").value as? Number)
                    ?.let { iluminacion = it.toFloat() }

                snapshot.child("movimiento")
                    .getValue(Boolean::class.java)
                    ?.let { movimiento = it }

                Log.d(
                    "CASA_IOT",
                    "Sensores recibidos: T=$temperatura, Luz=$iluminacion, Movimiento=$movimiento"
                )
            }

            override fun onCancelled(error: DatabaseError) {
                Log.e(
                    "CASA_IOT",
                    "Error al leer sensores ESP32: ${error.message}"
                )
            }
        }

        referenciaSensores.addValueEventListener(listener)

        onDispose {
            referenciaSensores.removeEventListener(listener)
        }
    }

    // Recibe el estado de los actuadores en tiempo real.
    DisposableEffect(rolActual) {

        if (rolActual.isBlank()) return@DisposableEffect onDispose { }

        val referenciaActuadores = database.child("actuadores")

        val listener = object : ValueEventListener {

            override fun onDataChange(snapshot: DataSnapshot) {

                val luzFirebase =
                    snapshot.child("luz")
                        .getValue(Boolean::class.java)

                val ventiladorFirebase =
                    snapshot.child("ventilador")
                        .getValue(Boolean::class.java)

                val alarmaFirebase =
                    snapshot.child("alarma")
                        .getValue(Boolean::class.java)

                val alarmaHabilitadaFirebase =
                    snapshot.child("alarmaHabilitada")
                        .getValue(Boolean::class.java)


                // ---------- LUZ ----------

                if (luzFirebase != null) {

                    if (comandoPendiente?.first == "luz") {

                        if (
                            luzFirebase ==
                            comandoPendiente?.second
                        ) {

                            luz = luzFirebase
                            comandoPendiente = null
                        }

                    } else {

                        luz = luzFirebase
                    }
                }


                // ---------- VENTILADOR ----------

                if (ventiladorFirebase != null) {

                    if (
                        comandoPendiente?.first ==
                        "ventilador"
                    ) {

                        if (
                            ventiladorFirebase ==
                            comandoPendiente?.second
                        ) {

                            ventilador =
                                ventiladorFirebase

                            comandoPendiente = null
                        }

                    } else {

                        ventilador =
                            ventiladorFirebase
                    }
                }


                // ---------- BUZZER SONANDO ----------

                alarmaFirebase?.let {
                    alarma = it
                }


                // ---------- ALARMA HABILITADA ----------

                alarmaHabilitadaFirebase?.let {
                    alarmaHabilitada = it
                }


                // ---------- MODO AUTOMATICO ----------

                snapshot.child("modoAutomatico")
                    .getValue(Boolean::class.java)
                    ?.let {
                        modoAutomatico = it
                    }

                Log.d(
                    "CASA_IOT",
                    "Modo actual: ${
                        if (modoAutomatico)
                            "AUTOMATICO"
                        else
                            "MANUAL"
                    } | Alarma habilitada: $alarmaHabilitada | Buzzer: $alarma"
                )
            }

            override fun onCancelled(error: DatabaseError) {
                Log.e(
                    "CASA_IOT",
                    "Error al leer actuadores ESP32: ${error.message}"
                )
            }
        }

        referenciaActuadores.addValueEventListener(listener)

        onDispose {
            referenciaActuadores.removeEventListener(listener)
        }
    }

    // Firebase conserva temporalmente una escritura si el teléfono queda sin red.
    fun enviarComandoActuador(nombre: String, estado: Boolean) {

        database.child("actuadores")
            .child(nombre)
            .setValue(estado)
            .addOnSuccessListener {
                Log.d(
                    "CASA_IOT",
                    "Comando enviado/encolado -> $nombre: $estado"
                )
            }
            .addOnFailureListener { error ->
                Log.e(
                    "CASA_IOT",
                    "Error al enviar $nombre: ${error.message}"
                )
            }
    }

    fun enviarComandoAES(comando: String) {

        try {

            val mensaje =
                cifrarAES256GCM(
                    comando,
                    AesSecrets.keyBytes
                )

            val paquete = mapOf(
                "iv" to mensaje.iv,
                "datos" to mensaje.datos,
                "tag" to mensaje.tag,
                "timestamp" to ServerValue.TIMESTAMP
            )

            database.child("seguridad")
                .child("comandoAES")
                .setValue(paquete)
                .addOnSuccessListener {

                    Log.d(
                        "AES_TEST",
                        "Comando AES enviado: $comando"
                    )

                    Log.d(
                        "AES_TEST",
                        "IV: ${mensaje.iv}"
                    )

                    Log.d(
                        "AES_TEST",
                        "DATOS CIFRADOS: ${mensaje.datos}"
                    )

                    Log.d(
                        "AES_TEST",
                        "TAG: ${mensaje.tag}"
                    )
                }
                .addOnFailureListener { error ->

                    Log.e(
                        "AES_TEST",
                        "Error enviando AES: ${error.message}"
                    )
                }

        } catch (e: Exception) {

            Log.e(
                "AES_TEST",
                "Error AES: ${e.message}"
            )
        }
    }

    fun verificarIntegridadReposo() {

        val referencia =
            database
                .child("seguridad")
                .child("integridadReposo")

        referencia.get()
            .addOnSuccessListener { snapshot ->

                // -------------------------------------------------
                // SI NO EXISTE, SE CREA EL DATO PROTEGIDO
                // -------------------------------------------------
                if (!snapshot.exists()) {

                    val datoOriginal =
                        "CONFIGURACION_CASA_IOT"

                    val hmac =
                        HmacSecurity.generarHmacSha256(
                            datoOriginal
                        )

                    val registro =
                        mapOf<String, Any>(
                            "dato" to datoOriginal,
                            "hmac" to hmac,
                            "timestamp" to ServerValue.TIMESTAMP
                        )

                    referencia
                        .setValue(registro)
                        .addOnSuccessListener {

                            Log.d(
                                "HMAC_FIREBASE",
                                "Dato protegido guardado correctamente"
                            )

                            Log.d(
                                "HMAC_FIREBASE",
                                "HMAC-SHA256 almacenado: $hmac"
                            )
                        }
                        .addOnFailureListener { error ->

                            Log.e(
                                "HMAC_FIREBASE",
                                "Error guardando dato: ${error.message}"
                            )
                        }

                    return@addOnSuccessListener
                }

                // -------------------------------------------------
                // SI YA EXISTE, SE VERIFICA SU INTEGRIDAD
                // -------------------------------------------------
                val datoGuardado =
                    snapshot
                        .child("dato")
                        .getValue(String::class.java)
                        ?: ""

                val hmacGuardado =
                    snapshot
                        .child("hmac")
                        .getValue(String::class.java)
                        ?: ""

                val integridadCorrecta =
                    HmacSecurity.verificarHmacSha256(
                        datoGuardado,
                        hmacGuardado
                    )

                Log.d(
                    "HMAC_FIREBASE",
                    "Dato leído: $datoGuardado"
                )

                Log.d(
                    "HMAC_FIREBASE",
                    if (integridadCorrecta)
                        "INTEGRIDAD EN REPOSO: OK"
                    else
                        "INTEGRIDAD EN REPOSO: DATO ALTERADO - RECHAZADO"
                )
            }
            .addOnFailureListener { error ->

                Log.e(
                    "HMAC_FIREBASE",
                    "Error leyendo dato protegido: ${error.message}"
                )
            }
    }

    when (pantalla) {

        "login" -> PantallaLogin { rol ->
            rolActual = rol
            pantalla = "monitoreo"

            Log.d(
                "CASA_IOT",
                "Usuario autenticado - Rol: $rol"
            )

            if (rol == "Administrador") {
                verificarIntegridadReposo()
            }
        }

        "monitoreo" -> PantallaMonitoreo(
            rol = rolActual,
            temperatura = temperatura,
            iluminacion = iluminacion,
            movimiento = movimiento,
            wifiConectado = wifiConectado,
            firebaseConectado = firebaseConectado,
            esp32Conectado = esp32Conectado,
            irControl = { pantalla = "control" },
            irUsuarios = { pantalla = "usuarios" },
            irSerial = {
                pantalla = "serial"
            },

            cerrarSesion = {
                FirebaseAuth.getInstance().signOut()

                rolActual = ""
                pantalla = "login"
                firebaseConectado = false
                esp32Conectado = false

                Log.d("CASA_IOT", "Sesión Firebase cerrada")
            }
        )

        "control" -> PantallaControl(
            rol = rolActual,
            luz = luz,
            ventilador = ventilador,
            alarma = alarmaHabilitada,

            modoAutomatico = modoAutomatico,

            cambiarModoAutomatico = {

                enviarComandoActuador(
                    "modoAutomatico",
                    it
                )
            },

            cambiarLuz = { nuevoEstado ->

                if (comandoPendiente == null) {

                    luz = nuevoEstado

                    comandoPendiente =
                        "luz" to nuevoEstado

                    enviarComandoAES(
                        if (nuevoEstado)
                            "LUZ_ON"
                        else
                            "LUZ_OFF"
                    )
                }
            },

            cambiarVentilador = { nuevoEstado ->

                if (comandoPendiente == null) {

                    ventilador = nuevoEstado

                    comandoPendiente =
                        "ventilador" to nuevoEstado

                    enviarComandoAES(
                        if (nuevoEstado)
                            "VENTILADOR_ON"
                        else
                            "VENTILADOR_OFF"
                    )
                }
            },

            cambiarAlarma = { nuevoEstado ->

                // La alarma se puede armar/desarmar siempre,
                // independiente de otros comandos pendientes.
                alarmaHabilitada =
                    nuevoEstado

                enviarComandoAES(
                    if (nuevoEstado)
                        "ALARMA_ON"
                    else
                        "ALARMA_OFF"
                )

                Log.d(
                    "CASA_IOT",
                    if (nuevoEstado)
                        "Alarma habilitada por administrador"
                    else
                        "Alarma deshabilitada por administrador"
                )
            },

            volver = {
                pantalla = "monitoreo"
            }
        )

        "usuarios" -> PantallaUsuarios(
            volver = {
                pantalla = "monitoreo"
            }
        )
        "serial" -> PantallaSerialUsb(
            volver = {
                pantalla = "monitoreo"
            }
        )

    }

}

/**
 * Pantalla de autenticación.
 * - Usa Firebase Authentication.
 * - Muestra un mensaje genérico de "Credenciales incorrectas".
 * - Después de 3 fallos bloquea indefinidamente ese correo en esta aplicación.
 * - El bloqueo persiste aunque se cierre la app y solo un Administrador puede quitarlo.
 */


@Composable
fun PantallaLogin(onLoginCorrecto: (String) -> Unit) {

    val context = LocalContext.current
    val auth = remember { FirebaseAuth.getInstance() }

    val database = remember {
        FirebaseDatabase.getInstance(DATABASE_URL).reference
    }

    val preferencias = remember {
        context.getSharedPreferences(
            "seguridad_login",
            Context.MODE_PRIVATE
        )
    }

    var correo by rememberSaveable { mutableStateOf("") }
    var password by rememberSaveable { mutableStateOf("") }
    var mensaje by rememberSaveable { mutableStateOf("") }
    var intentos by rememberSaveable { mutableStateOf(0) }
    var bloqueado by rememberSaveable { mutableStateOf(false) }

    var recuperacionEnviada by rememberSaveable {
        mutableStateOf(false)
    }

    fun correoNormalizado(): String = correo.trim().lowercase()

    fun claveSeguraCorreo(email: String): String =
        email.replace(Regex("[^a-zA-Z0-9]"), "_")

    fun claveIntentos(email: String) = "intentos_${claveSeguraCorreo(email)}"

    fun claveBloqueo(email: String) = "bloqueado_${claveSeguraCorreo(email)}"

    fun cargarEstado(email: String) {
        if (email.isBlank()) {
            intentos = 0
            bloqueado = false
            return
        }

        intentos = preferencias.getInt(claveIntentos(email), 0)
        bloqueado = preferencias.getBoolean(claveBloqueo(email), false)

        if (bloqueado) {
            mensaje = "Cuenta bloqueada por seguridad. Contacte al Administrador."
        }
    }

    fun limpiarIntentos(email: String) {
        if (email.isBlank()) return

        preferencias.edit()
            .remove(claveIntentos(email))
            .apply()

        intentos = 0
    }

    fun registrarIntentoFallido(texto: String) {

        val email = correoNormalizado()

        if (email.isBlank()) {
            mensaje = "Ingresa correo y contraseña"
            return
        }

        if (preferencias.getBoolean(claveBloqueo(email), false)) {
            bloqueado = true
            mensaje = "Cuenta bloqueada por seguridad. Contacte al Administrador."
            return
        }

        val nuevosIntentos =
            preferencias.getInt(claveIntentos(email), 0) + 1

        intentos = nuevosIntentos

        if (nuevosIntentos >= MAX_INTENTOS) {

            val bloqueadas =
                preferencias.getStringSet("cuentas_bloqueadas", emptySet())
                    ?.toMutableSet()
                    ?: mutableSetOf()

            bloqueadas.add(email)

            preferencias.edit()
                .putInt(claveIntentos(email), MAX_INTENTOS)
                .putBoolean(claveBloqueo(email), true)
                .putStringSet("cuentas_bloqueadas", bloqueadas)
                .apply()

            bloqueado = true
            mensaje = "Cuenta bloqueada por seguridad. Contacte al Administrador."

            Log.e(
                "CASA_IOT",
                "Cuenta bloqueada después de 3 intentos fallidos: $email"
            )

        } else {

            preferencias.edit()
                .putInt(claveIntentos(email), nuevosIntentos)
                .apply()

            mensaje = texto

            Log.w(
                "CASA_IOT",
                "Intento fallido $nuevosIntentos/$MAX_INTENTOS para $email"
            )
        }
    }

    // Recupera el bloqueo persistente cada vez que se escribe/cambia el correo.
    LaunchedEffect(correo.trim().lowercase()) {
        cargarEstado(correoNormalizado())
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(30.dp),
        verticalArrangement = Arrangement.Center
    ) {

        Text(
            "Casa Inteligente",
            style = MaterialTheme.typography.headlineMedium
        )

        Spacer(Modifier.height(24.dp))

        // El correo queda habilitado para permitir cambiar a otra cuenta.
        OutlinedTextField(
            value = correo,
            onValueChange = {
                correo = it
                mensaje = ""
            },
            label = { Text("Correo electrónico") },
            modifier = Modifier.fillMaxWidth()
        )

        Spacer(Modifier.height(12.dp))

        OutlinedTextField(
            value = password,
            onValueChange = { password = it },
            enabled = !bloqueado || recuperacionEnviada,
            label = { Text("Contraseña") },
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Password
            ),
            modifier = Modifier.fillMaxWidth()
        )

        Spacer(Modifier.height(20.dp))

        Button(
            modifier = Modifier.fillMaxWidth(),
            enabled = !bloqueado,
            onClick = {

                val email = correoNormalizado()

                if (email.isBlank() || password.isBlank()) {
                    mensaje = "Ingresa correo y contraseña"
                    return@Button
                }

                // No se revela si falló el correo o la contraseña.
                val formatoPasswordValido =
                    password.length >= 8 &&
                            password.any { it.isUpperCase() } &&
                            password.any { it.isLowerCase() } &&
                            password.any { it.isDigit() } &&
                            password.any { !it.isLetterOrDigit() }

                if (!formatoPasswordValido) {

                    registrarIntentoFallido("Credenciales incorrectas")

                    Log.w("CASA_IOT", "Credenciales incorrectas")

                } else {

                    auth.signInWithEmailAndPassword(email, password)
                        .addOnCompleteListener { task ->

                            if (task.isSuccessful) {

                                val uid = auth.currentUser?.uid

                                if (uid == null) {
                                    mensaje = "No fue posible validar la sesión"
                                    auth.signOut()
                                    return@addOnCompleteListener
                                }

                                database.child("usuarios")
                                    .child(uid)
                                    .child("rol")
                                    .get()
                                    .addOnSuccessListener { snapshot ->

                                        val rol = snapshot.getValue(String::class.java)

                                        if (rol != null) {

                                            limpiarIntentos(email)

                                            Log.d(
                                                "CASA_IOT",
                                                "Login Firebase correcto - Rol: $rol"
                                            )

                                            onLoginCorrecto(rol)

                                        } else {

                                            mensaje = "Usuario sin rol asignado"
                                            auth.signOut()
                                            Log.w("CASA_IOT", "Usuario autenticado sin rol")
                                        }
                                    }
                                    .addOnFailureListener {

                                        mensaje = "No fue posible consultar el rol"
                                        auth.signOut()
                                        Log.e("CASA_IOT", "Error al consultar rol")
                                    }

                            } else {

                                registrarIntentoFallido("Credenciales incorrectas")
                                Log.w("CASA_IOT", "Credenciales incorrectas en Firebase")
                            }
                        }
                }
            }
        ) {
            Text("Iniciar sesión")
        }

        Spacer(Modifier.height(12.dp))

        Text(mensaje)

        if (bloqueado) {

            Text(
                "🔒 Cuenta bloqueada por 3 intentos fallidos."
            )

            Spacer(Modifier.height(8.dp))

            if (!recuperacionEnviada) {

                Button(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {

                        val email = correoNormalizado()

                        if (email.isBlank()) {

                            mensaje =
                                "Ingresa tu correo para recuperar la contraseña"

                            return@Button
                        }

                        auth.sendPasswordResetEmail(email)
                            .addOnCompleteListener { task ->

                                if (task.isSuccessful) {

                                    recuperacionEnviada = true

                                    mensaje =
                                        "Correo de recuperación enviado. Revisa tu correo y cambia la contraseña."

                                    Log.d(
                                        "CASA_IOT",
                                        "Correo de recuperación enviado"
                                    )

                                } else {

                                    mensaje =
                                        "No fue posible enviar el correo de recuperación"

                                    Log.e(
                                        "CASA_IOT",
                                        "Error enviando recuperación",
                                        task.exception
                                    )
                                }
                            }
                    }
                ) {

                    Text("Recuperar contraseña")
                }

            } else {

                Text(
                    "📧 Revisa tu correo, cambia la contraseña y luego ingresa la nueva contraseña aquí."
                )

                Spacer(Modifier.height(8.dp))

                Button(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {

                        val email =
                            correoNormalizado()

                        if (
                            email.isBlank() ||
                            password.isBlank()
                        ) {

                            mensaje =
                                "Ingresa tu nueva contraseña"

                            return@Button
                        }

                        auth.signInWithEmailAndPassword(
                            email,
                            password
                        )
                            .addOnCompleteListener { task ->

                                if (task.isSuccessful) {

                                    // Recuperación validada.
                                    preferencias.edit()
                                        .remove(
                                            claveIntentos(email)
                                        )
                                        .remove(
                                            claveBloqueo(email)
                                        )
                                        .apply()

                                    val bloqueadas =
                                        preferencias.getStringSet(
                                            "cuentas_bloqueadas",
                                            emptySet()
                                        )
                                            ?.toMutableSet()
                                            ?: mutableSetOf()

                                    bloqueadas.remove(email)

                                    preferencias.edit()
                                        .putStringSet(
                                            "cuentas_bloqueadas",
                                            bloqueadas
                                        )
                                        .apply()

                                    intentos = 0
                                    bloqueado = false
                                    recuperacionEnviada = false

                                    mensaje =
                                        "Contraseña recuperada correctamente. Cuenta desbloqueada."

                                    auth.signOut()

                                    Log.d(
                                        "CASA_IOT",
                                        "Cuenta desbloqueada mediante recuperación de contraseña"
                                    )

                                } else {

                                    mensaje =
                                        "La contraseña todavía no es válida"

                                    Log.w(
                                        "CASA_IOT",
                                        "Validación de recuperación fallida"
                                    )
                                }
                            }
                    }
                ) {

                    Text(
                        "Validar nueva contraseña y desbloquear"
                    )
                }
            }

        } else {

            Text(
                "Intentos fallidos: $intentos / $MAX_INTENTOS"
            )
        }
    }
}

/**
 * Monitoreo real del sistema IoT.
 * Los valores ya no se modifican con sliders o switches:
 * llegan desde la ESP32 mediante Firebase Realtime Database.
 */
@Composable
fun PantallaMonitoreo(
    rol: String,
    temperatura: Float?,
    iluminacion: Float?,
    movimiento: Boolean?,
    wifiConectado: Boolean,
    firebaseConectado: Boolean,
    esp32Conectado: Boolean,
    irControl: () -> Unit,
    irUsuarios: () -> Unit,
    irSerial: () -> Unit,
    cerrarSesion: () -> Unit

) {

    val sistemaConectado =
        wifiConectado &&
                firebaseConectado &&
                esp32Conectado

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp)
    ) {

        Text(
            "Monitoreo",
            style = MaterialTheme.typography.headlineMedium
        )

        Text("Rol: $rol")

        Spacer(Modifier.height(16.dp))

        Text(
            if (sistemaConectado)
                "🟢 Sistema IoT conectado"
            else
                "🟡 Esperando conexión completa..."
        )

        Spacer(Modifier.height(8.dp))

        Text(
            "Wi-Fi: ${
                if (wifiConectado)
                    "Conectado"
                else
                    "Sin conexión"
            }"
        )

        Text(
            "Firebase: ${
                if (firebaseConectado)
                    "Conectado"
                else
                    "Reconectando..."
            }"
        )

        Text(
            "ESP32: ${
                if (esp32Conectado)
                    "Conectado"
                else
                    "Desconectado"
            }"
        )

        Spacer(Modifier.height(24.dp))

        if (temperatura != null) {

            Text(
                "Temperatura: ${"%.1f".format(temperatura)} °C"
            )

            if (temperatura >= 30f) {
                Text("⚠ TEMPERATURA ALTA")
                Text("Ventilación automática requerida")
            } else {
                Text("Temperatura normal")
            }

        } else {
            Text("Temperatura: esperando datos del ESP32...")
        }

        Spacer(Modifier.height(16.dp))

        if (iluminacion != null) {

            Text(
                "Iluminación: ${iluminacion.toInt()} %"
            )

            if (iluminacion < 30f) {
                Text("💡 Nivel de luz bajo")
            }

        } else {
            Text("Iluminación: esperando datos del ESP32...")
        }

        Spacer(Modifier.height(16.dp))

        Text(
            when (movimiento) {
                true -> "Movimiento: DETECTADO"
                false -> "Movimiento: No detectado"
                null -> "Movimiento: esperando datos del ESP32..."
            }
        )

        Spacer(Modifier.height(24.dp))

        if (!firebaseConectado) {
            Text(
                "Modo sin conexión: se muestran los últimos datos guardados localmente."
            )
        }

        Spacer(Modifier.height(16.dp))

        if (rol != "Técnico") {

            Button(onClick = irControl) {
                Text("Ir a Control")
            }
            Spacer(Modifier.height(8.dp))

            Button(
                modifier = Modifier.fillMaxWidth(),
                onClick = irSerial
            ) {
                Text("Prueba Serial USB")
            }

        } else {

            Text("Modo técnico: solo monitoreo")
        }

        if (rol == "Administrador") {

            Spacer(Modifier.height(8.dp))

            Button(onClick = irUsuarios) {
                Text("Gestionar usuarios")
            }
        }

        Spacer(Modifier.height(8.dp))

        OutlinedButton(onClick = cerrarSesion) {
            Text("Cerrar sesión")
        }
    }
}

/**
 * Pantalla de control manual de actuadores del hogar inteligente.
 * Aplica control de acceso basado en roles (RBAC):
 * - Administrador: controla Luz, Ventilador y Alarma.
 * - Usuario: controla Luz y Ventilador; la Alarma queda restringida.
 */
@Composable
fun PantallaControl(
    rol: String,
    luz: Boolean,
    ventilador: Boolean,
    alarma: Boolean,
    modoAutomatico: Boolean,
    cambiarModoAutomatico: (Boolean) -> Unit,
    cambiarLuz: (Boolean) -> Unit,
    cambiarVentilador: (Boolean) -> Unit,
    cambiarAlarma: (Boolean) -> Unit,
    volver: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp)
    ) {
        Text("Control", style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(24.dp))
        Text(
            "Modo de funcionamiento",
            style = MaterialTheme.typography.titleMedium
        )

        Spacer(Modifier.height(8.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {

            Column {

                Text(
                    if (modoAutomatico)
                        "🟢 AUTOMÁTICO"
                    else
                        "🔵 MANUAL"
                )

                Text(
                    if (modoAutomatico)
                        "Los dispositivos responden a los sensores"
                    else
                        "Control desde la aplicación"
                )
            }

            Switch(
                checked = modoAutomatico,
                onCheckedChange = cambiarModoAutomatico
            )
        }

        Spacer(Modifier.height(24.dp))

        // Switches de control sincronizados con Firebase Realtime Database
        ControlSwitch(
            "Luz",
            luz,
            cambiarLuz,
            habilitado = !modoAutomatico
        )

        ControlSwitch(
            "Ventilador",
            ventilador,
            cambiarVentilador,
            habilitado = !modoAutomatico
        )

        // Restricción de seguridad: solo el Administrador puede manipular la alarma
        if (rol == "Administrador") {

            ControlSwitch(
                "Alarma",
                alarma,
                cambiarAlarma,
                habilitado = true
            )

        } else {

            Text(
                "Alarma: solo disponible para Administrador"
            )
        }
        Spacer(Modifier.height(24.dp))

        Button(
            onClick = volver
        ) {
            Text("Volver a Monitoreo")
        }
    }
}

/**
 * Pantalla de administración de usuarios.
 * Además de crear cuentas, permite al Administrador desbloquear las cuentas
 * bloqueadas por 3 intentos fallidos en este dispositivo.
 */
@Composable
fun PantallaUsuarios(volver: () -> Unit) {

    val context = LocalContext.current

    val secondaryApp = remember {
        FirebaseApp.getApps(context)
            .find { it.name == "Secondary" }
            ?: FirebaseApp.initializeApp(
                context,
                FirebaseApp.getInstance().options,
                "Secondary"
            )!!
    }

    val database = remember {
        FirebaseDatabase.getInstance(DATABASE_URL).reference
    }

    val secondaryAuth = remember {
        FirebaseAuth.getInstance(secondaryApp)
    }

    val preferencias = remember {
        context.getSharedPreferences(
            "seguridad_login",
            Context.MODE_PRIVATE
        )
    }

    var nombre by rememberSaveable { mutableStateOf("") }
    var correo by rememberSaveable { mutableStateOf("") }
    var password by rememberSaveable { mutableStateOf("") }
    var rol by rememberSaveable { mutableStateOf("Usuario") }
    var mensaje by rememberSaveable { mutableStateOf("") }

    var seccionUsuarios by rememberSaveable {
        mutableStateOf("lista")
    }

    var usuarios by remember {
        mutableStateOf<List<UsuarioListado>>(emptyList())
    }
    var usuarioEditando by remember {
        mutableStateOf<UsuarioListado?>(null)
    }

    var nombreEditado by rememberSaveable {
        mutableStateOf("")
    }

    var rolEditado by rememberSaveable {
        mutableStateOf("Usuario")
    }

    var usuarioAEliminar by remember {
        mutableStateOf<UsuarioListado?>(null)
    }

    val uidAdministradorActual =
        FirebaseAuth.getInstance().currentUser?.uid
    DisposableEffect(Unit) {

        val referenciaUsuarios =
            database.child("usuarios")

        val listener =
            object : ValueEventListener {

                override fun onDataChange(
                    snapshot: DataSnapshot
                ) {

                    usuarios =
                        snapshot.children.mapNotNull { usuario ->

                            val uid =
                                usuario.key
                                    ?: return@mapNotNull null

                            val nombreUsuario =
                                usuario.child("nombre")
                                    .getValue(String::class.java)
                                    ?: ""

                            val correoUsuario =
                                usuario.child("correo")
                                    .getValue(String::class.java)
                                    ?: ""

                            val rolUsuario =
                                usuario.child("rol")
                                    .getValue(String::class.java)
                                    ?: ""

                            UsuarioListado(
                                uid = uid,
                                nombre = nombreUsuario,
                                correo = correoUsuario,
                                rol = rolUsuario
                            )
                        }

                    Log.d(
                        "CASA_IOT",
                        "Usuarios cargados: ${usuarios.size}"
                    )
                }

                override fun onCancelled(
                    error: DatabaseError
                ) {

                    Log.e(
                        "CASA_IOT",
                        "Error cargando usuarios: ${error.message}"
                    )
                }
            }

        referenciaUsuarios
            .addValueEventListener(listener)

        onDispose {

            referenciaUsuarios
                .removeEventListener(listener)
        }
    }

    var cuentasBloqueadas by remember {
        mutableStateOf(
            preferencias.getStringSet("cuentas_bloqueadas", emptySet())
                ?.toSet()
                ?: emptySet()
        )
    }

    fun claveSeguraCorreo(email: String): String =
        email.replace(Regex("[^a-zA-Z0-9]"), "_")

    fun desbloquearCuenta(email: String) {

        val clave = claveSeguraCorreo(email)
        val nuevasBloqueadas = cuentasBloqueadas.toMutableSet()
        nuevasBloqueadas.remove(email)

        preferencias.edit()
            .remove("intentos_$clave")
            .remove("bloqueado_$clave")
            .putStringSet("cuentas_bloqueadas", nuevasBloqueadas)
            .apply()

        cuentasBloqueadas = nuevasBloqueadas.toSet()
        mensaje = "Cuenta desbloqueada: $email"

        Log.d(
            "CASA_IOT",
            "Administrador desbloqueó la cuenta: $email"
        )
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(24.dp)
    ) {

        item {

            Column(
                modifier = Modifier.fillMaxWidth()
            ) {

                Text(
                    "Gestionar usuarios",
                    style = MaterialTheme.typography.headlineMedium
                )

                Spacer(Modifier.height(16.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {

                    Button(
                        modifier = Modifier.weight(1f),
                        onClick = {
                            seccionUsuarios = "lista"
                        }
                    ) {
                        Text("Usuarios")
                    }

                    Button(
                        modifier = Modifier.weight(1f),
                        onClick = {
                            seccionUsuarios = "crear"
                        }
                    ) {
                        Text("Crear")
                    }
                }

                Spacer(Modifier.height(20.dp))

                if (seccionUsuarios == "lista") {

                    Text(
                        "Usuarios registrados",
                        style = MaterialTheme.typography.titleMedium
                    )

                    Spacer(Modifier.height(8.dp))

                    if (usuarios.isEmpty()) {

                        Text("No hay usuarios registrados.")

                    } else {

                        usuarios.forEach { usuario ->

                            Card(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp)
                            ) {

                                Column(
                                    modifier = Modifier.padding(12.dp)
                                ) {

                                    Text(
                                        usuario.nombre,
                                        style = MaterialTheme.typography.titleSmall
                                    )

                                    Text(usuario.correo)

                                    Text(
                                        "Rol: ${usuario.rol}"
                                    )

                                    Spacer(Modifier.height(8.dp))

                                    val cuentaProtegida =
                                        usuario.uid == uidAdministradorActual ||
                                                usuario.rol == "ESP32"

                                    if (cuentaProtegida) {

                                        Text(
                                            "🔒 Cuenta protegida"
                                        )

                                    } else {

                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement =
                                                Arrangement.spacedBy(8.dp)
                                        ) {

                                            Button(
                                                modifier = Modifier.weight(1f),
                                                onClick = {

                                                    usuarioEditando = usuario
                                                    nombreEditado = usuario.nombre
                                                    rolEditado = usuario.rol
                                                }
                                            ) {
                                                Text("Editar")
                                            }

                                            OutlinedButton(
                                                modifier = Modifier.weight(1f),
                                                onClick = {

                                                    usuarioAEliminar = usuario
                                                }
                                            ) {
                                                Text("Eliminar")
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    usuarioEditando?.let { usuario ->

                        Spacer(Modifier.height(20.dp))

                        HorizontalDivider()

                        Spacer(Modifier.height(16.dp))

                        Text(
                            "Editar usuario",
                            style = MaterialTheme.typography.titleMedium
                        )

                        Spacer(Modifier.height(12.dp))

                        OutlinedTextField(
                            value = nombreEditado,
                            onValueChange = {
                                nombreEditado = it
                            },
                            label = {
                                Text("Nombre")
                            },
                            modifier = Modifier.fillMaxWidth()
                        )

                        Spacer(Modifier.height(12.dp))

                        Text(
                            "Correo: ${usuario.correo}"
                        )

                        Spacer(Modifier.height(12.dp))

                        Text(
                            "Rol seleccionado: $rolEditado"
                        )

                        Spacer(Modifier.height(8.dp))

                        Row(
                            horizontalArrangement =
                                Arrangement.spacedBy(8.dp)
                        ) {

                            Button(
                                onClick = {
                                    rolEditado = "Administrador"
                                }
                            ) {
                                Text("Admin")
                            }

                            Button(
                                onClick = {
                                    rolEditado = "Usuario"
                                }
                            ) {
                                Text("Usuario")
                            }

                            Button(
                                onClick = {
                                    rolEditado = "Técnico"
                                }
                            ) {
                                Text("Técnico")
                            }
                        }

                        Spacer(Modifier.height(16.dp))

                        Button(
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {

                                if (nombreEditado.isBlank()) {

                                    mensaje =
                                        "El nombre no puede estar vacío"

                                } else {

                                    val cambios =
                                        mapOf<String, Any>(
                                            "nombre" to nombreEditado.trim(),
                                            "rol" to rolEditado
                                        )

                                    database
                                        .child("usuarios")
                                        .child(usuario.uid)
                                        .updateChildren(cambios)
                                        .addOnSuccessListener {

                                            mensaje =
                                                "Usuario actualizado correctamente"

                                            usuarioEditando = null
                                        }
                                        .addOnFailureListener { error ->

                                            mensaje =
                                                "Error al actualizar usuario"

                                            Log.e(
                                                "CASA_IOT",
                                                "Error actualizando usuario: ${error.message}"
                                            )
                                        }
                                }
                            }
                        ) {
                            Text("Guardar cambios")
                        }

                        Spacer(Modifier.height(8.dp))

                        OutlinedButton(
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                usuarioEditando = null
                            }
                        ) {
                            Text("Cancelar")
                        }
                    }

                    Spacer(Modifier.height(20.dp))
                    HorizontalDivider()
                    Spacer(Modifier.height(20.dp))

                    Text(
                        "Cuentas bloqueadas",
                        style = MaterialTheme.typography.titleMedium
                    )

                    if (cuentasBloqueadas.isEmpty()) {
                        Text("No hay cuentas bloqueadas en este dispositivo.")
                    } else {
                        cuentasBloqueadas.sorted().forEach { emailBloqueado ->

                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {

                                Text(
                                    "🔒 $emailBloqueado",
                                    modifier = Modifier.weight(1f)
                                )

                                Spacer(Modifier.width(8.dp))

                                Button(
                                    onClick = { desbloquearCuenta(emailBloqueado) }
                                ) {
                                    Text("Desbloquear")
                                }
                            }
                        }
                    }

                } else {

                    Text(
                        "Crear nuevo usuario",
                        style = MaterialTheme.typography.titleMedium
                    )


                    Spacer(Modifier.height(12.dp))

                    OutlinedTextField(
                        value = nombre,
                        onValueChange = { nombre = it },
                        label = { Text("Nombre") },
                        modifier = Modifier.fillMaxWidth()
                    )

                    Spacer(Modifier.height(12.dp))

                    OutlinedTextField(
                        value = correo,
                        onValueChange = { correo = it },
                        label = { Text("Correo electrónico") },
                        modifier = Modifier.fillMaxWidth()
                    )

                    Spacer(Modifier.height(12.dp))

                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        label = { Text("Contraseña") },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Password
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )

                    Spacer(Modifier.height(16.dp))

                    Text("Rol seleccionado: $rol")

                    Row {
                        Button(onClick = { rol = "Administrador" }) { Text("Admin") }
                        Spacer(Modifier.width(8.dp))
                        Button(onClick = { rol = "Usuario" }) { Text("Usuario") }
                        Spacer(Modifier.width(8.dp))
                        Button(onClick = { rol = "Técnico" }) { Text("Técnico") }
                    }

                    Spacer(Modifier.height(20.dp))

                    Button(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {

                            val segura =
                                password.length >= 8 &&
                                        password.any { it.isUpperCase() } &&
                                        password.any { it.isLowerCase() } &&
                                        password.any { it.isDigit() } &&
                                        password.any { !it.isLetterOrDigit() }

                            when {

                                nombre.isBlank() || correo.isBlank() || password.isBlank() -> {
                                    mensaje = "Completa todos los campos"
                                }

                                !segura -> {
                                    mensaje = "La contraseña no cumple los requisitos"
                                }

                                else -> {

                                    val rolCreado = rol

                                    secondaryAuth
                                        .createUserWithEmailAndPassword(
                                            correo.trim(),
                                            password
                                        )
                                        .addOnCompleteListener { task ->

                                            if (task.isSuccessful) {

                                                val nuevoUid = secondaryAuth.currentUser?.uid

                                                if (nuevoUid != null) {

                                                    val datosUsuario = mapOf(
                                                        "nombre" to nombre.trim(),
                                                        "correo" to correo.trim(),
                                                        "rol" to rolCreado
                                                    )

                                                    database.child("usuarios")
                                                        .child(nuevoUid)
                                                        .setValue(datosUsuario)
                                                        .addOnSuccessListener {

                                                            Log.d(
                                                                "CASA_IOT",
                                                                "Nuevo usuario creado - Rol: $rolCreado"
                                                            )

                                                            mensaje = "Usuario creado correctamente"
                                                            secondaryAuth.signOut()

                                                            nombre = ""
                                                            correo = ""
                                                            password = ""
                                                            rol = "Usuario"
                                                        }
                                                }

                                            } else {

                                                mensaje = "No se pudo crear el usuario"
                                                Log.w(
                                                    "CASA_IOT",
                                                    "Error al crear usuario",
                                                    task.exception
                                                )
                                            }
                                        }
                                }
                            }
                        }
                    ) {
                        Text("Crear usuario")
                    }

                    Spacer(Modifier.height(12.dp))
                    Text(mensaje)

                } // ← CIERRA seccionUsuarios == "crear"

                Spacer(Modifier.height(16.dp))

                OutlinedButton(
                    onClick = volver
                ) {
                    Text("Volver a Monitoreo")
                }

            } // cierra Column interna

        } // cierra item

    } // cierra LazyColumn

    // =====================================================
// CONFIRMAR ELIMINACIÓN DE USUARIO
// =====================================================

    usuarioAEliminar?.let { usuario ->

        AlertDialog(
            onDismissRequest = {
                usuarioAEliminar = null
            },

            title = {
                Text("Eliminar usuario")
            },

            text = {
                Text(
                    "¿Seguro que quieres eliminar a ${usuario.nombre}?"
                )
            },

            confirmButton = {

                Button(
                    onClick = {

                        database
                            .child("usuarios")
                            .child(usuario.uid)
                            .removeValue()
                            .addOnSuccessListener {

                                val clave =
                                    claveSeguraCorreo(
                                        usuario.correo
                                    )

                                val bloqueadas =
                                    preferencias
                                        .getStringSet(
                                            "cuentas_bloqueadas",
                                            emptySet()
                                        )
                                        ?.toMutableSet()
                                        ?: mutableSetOf()

                                bloqueadas.remove(
                                    usuario.correo
                                )

                                preferencias
                                    .edit()
                                    .remove(
                                        "intentos_$clave"
                                    )
                                    .remove(
                                        "bloqueado_$clave"
                                    )
                                    .putStringSet(
                                        "cuentas_bloqueadas",
                                        bloqueadas
                                    )
                                    .apply()

                                cuentasBloqueadas =
                                    bloqueadas.toSet()

                                usuarioAEliminar = null
                                usuarioEditando = null

                                mensaje =
                                    "Usuario eliminado correctamente"

                                Log.d(
                                    "CASA_IOT",
                                    "Usuario eliminado: ${usuario.correo}"
                                )
                            }
                            .addOnFailureListener { error ->

                                mensaje =
                                    "Error al eliminar usuario"

                                Log.e(
                                    "CASA_IOT",
                                    "Error eliminando usuario: ${error.message}"
                                )
                            }
                    }
                ) {
                    Text("Eliminar")
                }
            },

            dismissButton = {

                OutlinedButton(
                    onClick = {
                        usuarioAEliminar = null
                    }
                ) {
                    Text("Cancelar")
                }
            }
        )
    }

} // cierra PantallaUsuarios
/**
 * Componente reutilizable de Jetpack Compose que renderiza una fila con el nombre
 * del actuador, su estado actual ("ENCENDIDO" / "APAGADO") y un Switch interactivo.
 */
@Composable
fun ControlSwitch(
    nombre: String,
    estado: Boolean,
    cambiarEstado: (Boolean) -> Unit,
    habilitado: Boolean = true
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {

        Text(
            "$nombre: ${if (estado) "ENCENDIDO" else "APAGADO"}"
        )

        Switch(
            checked = estado,
            onCheckedChange = cambiarEstado,
            enabled = habilitado
        )
    }
}
