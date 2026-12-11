package cl.inacap.casainteligente

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.usb.UsbManager
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val ACTION_USB_PERMISSION =
    "cl.inacap.casainteligente.USB_PERMISSION"

@Composable
fun PantallaSerialUsb(
    volver: () -> Unit
) {

    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val usbManager = remember {
        context.getSystemService(
            Context.USB_SERVICE
        ) as UsbManager
    }

    var puerto by remember {
        mutableStateOf<UsbSerialPort?>(null)
    }

    var estado by remember {
        mutableStateOf("ESP32 no conectado")
    }

    var respuesta by remember {
        mutableStateOf("—")
    }

    // ==================================================
    // CERRAR PUERTO CUANDO SE SALE DE LA PANTALLA
    // ==================================================

    DisposableEffect(Unit) {

        onDispose {

            try {
                puerto?.close()
            } catch (_: Exception) {
            }
        }
    }

    // ==================================================
    // CONECTAR ESP32
    // ==================================================

    fun conectar() {

        try {

            // ------------------------------------------
            // COMPROBAR USB HOST / OTG
            // ------------------------------------------

            if (
                !context.packageManager.hasSystemFeature(
                    PackageManager.FEATURE_USB_HOST
                )
            ) {

                estado =
                    "Este teléfono no soporta USB Host / OTG"

                return
            }

            // ------------------------------------------
            // BUSCAR DISPOSITIVOS SERIAL
            // ------------------------------------------

            val drivers =
                UsbSerialProber
                    .getDefaultProber()
                    .findAllDrivers(
                        usbManager
                    )

            if (drivers.isEmpty()) {

                estado =
                    if (
                        usbManager.deviceList.isEmpty()
                    ) {

                        "No se detectó ningún dispositivo USB"

                    } else {

                        "USB detectado, pero no se encontró puerto Serial compatible"
                    }

                return
            }

            val driver =
                drivers.first()

            val dispositivo =
                driver.device

            // ------------------------------------------
            // SOLICITAR PERMISO USB
            // ------------------------------------------

            if (
                !usbManager.hasPermission(
                    dispositivo
                )
            ) {

                val intent =
                    Intent(
                        ACTION_USB_PERMISSION
                    ).apply {

                        setPackage(
                            context.packageName
                        )
                    }

                val permiso =
                    PendingIntent.getBroadcast(
                        context,
                        0,
                        intent,
                        PendingIntent.FLAG_IMMUTABLE or
                                PendingIntent.FLAG_UPDATE_CURRENT
                    )

                usbManager.requestPermission(
                    dispositivo,
                    permiso
                )

                estado =
                    "Acepta el permiso USB y pulsa Conectar ESP32 nuevamente"

                return
            }

            // ------------------------------------------
            // ABRIR PUERTO SERIAL
            // ------------------------------------------

            estado =
                "Abriendo puerto Serial..."

            scope.launch {

                val resultado =
                    withContext(
                        Dispatchers.IO
                    ) {

                        runCatching {

                            val conexion =
                                usbManager.openDevice(
                                    dispositivo
                                )
                                    ?: error(
                                        "No se pudo abrir el dispositivo USB"
                                    )

                            val port =
                                driver.ports.firstOrNull()

                            if (port == null) {

                                conexion.close()

                                error(
                                    "No se encontró puerto Serial"
                                )
                            }

                            try {

                                port.open(
                                    conexion
                                )

                                port.setParameters(
                                    115200,
                                    8,
                                    UsbSerialPort.STOPBITS_1,
                                    UsbSerialPort.PARITY_NONE
                                )

                                port

                            } catch (e: Exception) {

                                try {
                                    port.close()
                                } catch (_: Exception) {
                                }

                                try {
                                    conexion.close()
                                } catch (_: Exception) {
                                }

                                throw e
                            }
                        }
                    }

                resultado
                    .onSuccess { port ->

                        puerto = port

                        estado =
                            "ESP32 conectado por USB ✅"

                        respuesta =
                            "Puerto Serial listo a 115200 baud"
                    }
                    .onFailure { error ->

                        puerto = null

                        estado =
                            "Error USB: ${error.message}"
                    }
            }

        } catch (e: Exception) {

            puerto = null

            estado =
                "Error al conectar: ${e.javaClass.simpleName}: ${e.message}"
        }
    }

    // ==================================================
    // DESCONECTAR
    // ==================================================

    fun desconectar() {

        val port =
            puerto

        puerto = null

        scope.launch(
            Dispatchers.IO
        ) {

            try {

                port?.close()

            } catch (_: Exception) {
            }
        }

        estado =
            "ESP32 desconectado"

        respuesta =
            "—"
    }

    // ==================================================
    // ENVIAR Y RECIBIR DATOS SERIAL
    // ==================================================

    fun enviar(
        comando: String
    ) {

        val port =
            puerto

        if (port == null) {

            respuesta =
                "Primero conecta el ESP32"

            return
        }

        scope.launch {

            respuesta =
                "TX → $comando"

            val resultado =
                withContext(
                    Dispatchers.IO
                ) {

                    runCatching {

                        // --------------------------------
                        // ENVIAR
                        // --------------------------------

                        val mensaje =
                            "$comando\n"
                                .toByteArray(
                                    Charsets.UTF_8
                                )

                        port.write(
                            mensaje,
                            1500
                        )

                        // --------------------------------
                        // RECIBIR
                        // --------------------------------

                        val buffer =
                            ByteArray(
                                4096
                            )

                        val texto =
                            StringBuilder()

                        val limite =
                            System.currentTimeMillis() +
                                    2500

                        while (
                            System.currentTimeMillis() <
                            limite
                        ) {

                            val cantidad =
                                port.read(
                                    buffer,
                                    300
                                )

                            if (
                                cantidad > 0
                            ) {

                                texto.append(
                                    String(
                                        buffer,
                                        0,
                                        cantidad,
                                        Charsets.UTF_8
                                    )
                                )

                                val recibido =
                                    texto.toString()

                                // ------------------------
                                // PING
                                // ------------------------

                                if (
                                    comando == "PING" &&
                                    recibido.contains(
                                        "PONG"
                                    )
                                ) {

                                    break
                                }

                                // ------------------------
                                // ESTADO
                                // ------------------------

                                if (
                                    comando == "ESTADO" &&
                                    recibido.contains(
                                        "Movimiento="
                                    )
                                ) {

                                    break
                                }

                                // ------------------------
                                // BUFFER
                                // ------------------------

                                if (
                                    comando == "BUFFER" &&
                                    recibido.contains(
                                        "BUFFER="
                                    )
                                ) {

                                    break
                                }
                            }
                        }

                        texto
                            .toString()
                            .trim()
                    }
                }

            resultado
                .onSuccess { texto ->

                    respuesta =
                        if (
                            texto.isBlank()
                        ) {

                            "Comando enviado, pero no se recibió respuesta"

                        } else {

                            "RX ↓\n$texto"
                        }
                }
                .onFailure { error ->

                    respuesta =
                        "Error Serial: ${error.message}"

                    estado =
                        "Conexión Serial perdida"

                    try {

                        puerto?.close()

                    } catch (_: Exception) {
                    }

                    puerto = null
                }
        }
    }

    // ==================================================
    // INTERFAZ
    // ==================================================

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(
                rememberScrollState()
            )
            .padding(
                24.dp
            )
    ) {

        Text(
            text = "Prueba Serial USB",
            style =
                MaterialTheme
                    .typography
                    .headlineMedium
        )

        Spacer(
            modifier =
                Modifier.height(
                    16.dp
                )
        )

        Text(
            text = "Estado:"
        )

        Text(
            text = estado
        )

        Spacer(
            modifier =
                Modifier.height(
                    8.dp
                )
        )

        Text(
            text =
                "Serial: 115200 baud · 8N1"
        )

        Spacer(
            modifier =
                Modifier.height(
                    20.dp
                )
        )

        // ==================================================
        // BOTÓN CONECTAR
        // ==================================================

        Button(
            modifier =
                Modifier.fillMaxWidth(),

            enabled =
                puerto == null,

            onClick = {

                conectar()
            }
        ) {

            Text(
                text =
                    "Conectar ESP32"
            )
        }

        Spacer(
            modifier =
                Modifier.height(
                    8.dp
                )
        )

        // ==================================================
        // BOTÓN DESCONECTAR
        // ==================================================

        OutlinedButton(
            modifier =
                Modifier.fillMaxWidth(),

            enabled =
                puerto != null,

            onClick = {

                desconectar()
            }
        ) {

            Text(
                text =
                    "Desconectar"
            )
        }

        Spacer(
            modifier =
                Modifier.height(
                    24.dp
                )
        )

        // ==================================================
        // PING
        // ==================================================

        Button(
            modifier =
                Modifier.fillMaxWidth(),

            enabled =
                puerto != null,

            onClick = {

                enviar(
                    "PING"
                )
            }
        ) {

            Text(
                text =
                    "Enviar PING"
            )
        }

        Spacer(
            modifier =
                Modifier.height(
                    8.dp
                )
        )

        // ==================================================
        // ESTADO
        // ==================================================

        Button(
            modifier =
                Modifier.fillMaxWidth(),

            enabled =
                puerto != null,

            onClick = {

                enviar(
                    "ESTADO"
                )
            }
        ) {

            Text(
                text =
                    "Solicitar ESTADO"
            )
        }

        Spacer(
            modifier =
                Modifier.height(
                    8.dp
                )
        )

        // ==================================================
        // BUFFER
        // ==================================================

        Button(
            modifier =
                Modifier.fillMaxWidth(),

            enabled =
                puerto != null,

            onClick = {

                enviar(
                    "BUFFER"
                )
            }
        ) {

            Text(
                text =
                    "Consultar BUFFER"
            )
        }

        Spacer(
            modifier =
                Modifier.height(
                    24.dp
                )
        )

        // ==================================================
        // RESPUESTA
        // ==================================================

        Text(
            text =
                "Respuesta recibida:",

            style =
                MaterialTheme
                    .typography
                    .titleMedium
        )

        Spacer(
            modifier =
                Modifier.height(
                    8.dp
                )
        )

        Text(
            text =
                respuesta
        )

        Spacer(
            modifier =
                Modifier.height(
                    32.dp
                )
        )

        // ==================================================
        // VOLVER
        // ==================================================

        OutlinedButton(
            modifier =
                Modifier.fillMaxWidth(),

            onClick = {

                desconectar()

                volver()
            }
        ) {

            Text(
                text =
                    "Volver"
            )
        }

        Spacer(
            modifier =
                Modifier.height(
                    24.dp
                )
        )
    }
}