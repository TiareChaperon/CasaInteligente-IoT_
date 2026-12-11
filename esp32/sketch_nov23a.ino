#define ENABLE_USER_AUTH
#define ENABLE_DATABASE

#include <WiFi.h>
#include <WiFiClientSecure.h>
#include <FirebaseClient.h>
#include <DHT.h>
#include <time.h>
#include "mbedtls/gcm.h"
#include "mbedtls/base64.h"
#include "secrets.h"

// ======================================================
// CASA INTELIGENTE - ESP32
// ======================================================
// - Firebase Authentication + Realtime Database
// - TLS con validacion de certificado
// - AES-256-GCM para comandos Android -> ESP32
// - Stream SSE para comandos en tiempo real
// - Reconexión Wi-Fi automatica
// - Buffer temporal de sensores cuando no hay conexion
// - Control automatico local aun sin Internet
// - Consola Serial de diagnostico (PING / ESTADO / BUFFER)
// ======================================================

// ======================================================
// FIREBASE
// ======================================================

WiFiClientSecure ssl_client;
WiFiClientSecure stream_ssl_client;

using AsyncClient = AsyncClientClass;

AsyncClient aClient(ssl_client);
AsyncClient streamClient(stream_ssl_client);

UserAuth user_auth(
  FIREBASE_API_KEY,
  FIREBASE_USER_EMAIL,
  FIREBASE_USER_PASSWORD,
  3000
);

FirebaseApp app;
RealtimeDatabase Database;

bool firebaseConfigurado = false;
bool firebaseIniciado = false;
bool streamAESIniciado = false;
volatile bool nuevoComandoAESStream = false;

bool horaSincronizada = false;
bool tlsConfigurado = false;

// ======================================================
// PINES
// ======================================================

#define DHT_PIN 4
#define PIR_PIN 27
#define LED_AZUL 14
#define BUZZER_PIN 26
#define MOTOR_PIN 33
#define LDR_PIN 34
#define DHTTYPE DHT22

DHT dht(DHT_PIN, DHTTYPE);

// ======================================================
// TIEMPOS
// ======================================================

// DHT22 no necesita lecturas continuas.
// Reduce trafico, procesamiento y consumo.
const unsigned long INTERVALO_SENSORES = 2500;
const unsigned long INTERVALO_ACTUADORES = 1000;
const unsigned long INTERVALO_RECONEXION = 5000;
const unsigned long INTERVALO_INICIO_FIREBASE = 5000;
const unsigned long INTERVALO_SYNC_BUFFER = 300;

unsigned long ultimoEnvioSensores = 0;
unsigned long ultimaLecturaActuadores = 0;
unsigned long ultimoIntentoWiFi = 0;
unsigned long ultimoIntentoFirebase = 0;
unsigned long ultimoSyncBuffer = 0;

// ======================================================
// ESTADO GENERAL
// ======================================================

bool modoAutomatico = true;

float temperaturaActual = 0.0;
float humedadActual = 0.0;
int iluminacionActual = 0;
bool movimientoActual = false;
bool sensoresValidos = false;

bool estadoLuz = false;
bool estadoVentilador = false;
bool estadoAlarma = false;
bool alarmaHabilitada = false;

// ======================================================
// PARAMETROS AUTOMATICOS
// ======================================================

const float TEMP_ENCENDER = 24.0;
const float TEMP_APAGAR = 23.0;

const int LUZ_ENCENDER = 60;
const int LUZ_APAGAR = 70;

const unsigned long DURACION_ALARMA = 3000;

bool movimientoAnterior = false;
unsigned long inicioAlarma = 0;

// ======================================================
// BUFFER OFFLINE DEL ESP32
// ======================================================
// 120 lecturas x 2.5 s = aprox. 5 minutos de respaldo
// temporal en RAM. Si se llena, reemplaza la mas antigua.
// Al volver Firebase, se sincroniza una lectura por ciclo
// hacia /sensores/historialOffline/...
// ======================================================

struct LecturaSensor {
  float temperatura;
  float humedad;
  int iluminacion;
  bool movimiento;
  uint32_t epoch;
  uint32_t secuencia;
};

const int CAPACIDAD_BUFFER_OFFLINE = 120;

LecturaSensor bufferOffline[CAPACIDAD_BUFFER_OFFLINE];

int inicioBufferOffline = 0;
int cantidadBufferOffline = 0;

uint32_t secuenciaLecturas = 0;
uint32_t lecturasDescartadas = 0;

// ======================================================
// UTILIDADES
// ======================================================

void imprimirHex(
  const unsigned char *datos,
  size_t largo
) {
  for (size_t i = 0; i < largo; i++) {
    if (datos[i] < 16) {
      Serial.print("0");
    }
    Serial.print(datos[i], HEX);
  }
  Serial.println();
}

uint32_t obtenerEpochSeguro() {
  time_t ahora = time(nullptr);

  if (ahora >= 1700000000) {
    return static_cast<uint32_t>(ahora);
  }

  return 0;
}

// ======================================================
// WIFI
// ======================================================

void imprimirDatosWiFi() {
  Serial.println("Wi-Fi conectado");
  Serial.print("IP ESP32: ");
  Serial.println(WiFi.localIP());
}

void conectarWiFiInicial() {

  Serial.println();
  Serial.print("Conectando a Wi-Fi");

  WiFi.mode(WIFI_STA);
  WiFi.setAutoReconnect(true);
  WiFi.persistent(false);

  // Ahorro de energia compatible con Wi-Fi STA.
  WiFi.setSleep(true);

  WiFi.begin(
    WIFI_SSID,
    WIFI_PASSWORD
  );

  unsigned long inicio = millis();

  while (
    WiFi.status() != WL_CONNECTED &&
    millis() - inicio < 12000
  ) {
    Serial.print(".");
    delay(300);
  }

  Serial.println();

  if (WiFi.status() == WL_CONNECTED) {
    imprimirDatosWiFi();
    Serial.println("Ahorro de energia Wi-Fi: ACTIVO");
  } else {
    Serial.println(
      "Wi-Fi no disponible al iniciar. "
      "El sistema continuara en modo local."
    );
  }
}

void mantenerWiFi() {

  if (WiFi.status() == WL_CONNECTED) {
    return;
  }

  // Si se perdio Wi-Fi, el stream debera abrirse de nuevo
  // cuando Firebase vuelva a estar listo.
  streamAESIniciado = false;

  if (
    millis() - ultimoIntentoWiFi <
    INTERVALO_RECONEXION
  ) {
    return;
  }

  ultimoIntentoWiFi = millis();

  Serial.println(
    "Wi-Fi perdido. Intentando reconectar..."
  );

  WiFi.disconnect();
  WiFi.begin(
    WIFI_SSID,
    WIFI_PASSWORD
  );
}

// ======================================================
// HORA NTP
// ======================================================

bool sincronizarHora() {

  if (WiFi.status() != WL_CONNECTED) {
    return false;
  }

  Serial.println();
  Serial.print("Sincronizando hora NTP");

  configTime(
    0,
    0,
    "pool.ntp.org",
    "time.nist.gov"
  );

  unsigned long inicio = millis();

  while (
    time(nullptr) < 1700000000 &&
    millis() - inicio < 15000
  ) {
    Serial.print(".");
    delay(500);
  }

  if (time(nullptr) >= 1700000000) {
    Serial.println();
    Serial.println(
      "Hora sincronizada correctamente"
    );
    return true;
  }

  Serial.println();
  Serial.println(
    "No se pudo sincronizar NTP. "
    "Se reintentara automaticamente."
  );

  return false;
}

// ======================================================
// TLS + FIREBASE
// ======================================================

void configurarTLS() {

  if (tlsConfigurado) {
    return;
  }

  ssl_client.useBuiltinCACertBundle();
  ssl_client.setConnectionTimeout(5000);
  ssl_client.setHandshakeTimeout(10);

  stream_ssl_client.useBuiltinCACertBundle();
  stream_ssl_client.setConnectionTimeout(5000);
  stream_ssl_client.setHandshakeTimeout(10);

  tlsConfigurado = true;

  Serial.println(
    "TLS configurado con validacion de certificado"
  );
}

void intentarConfigurarFirebase() {

  if (firebaseConfigurado) {
    return;
  }

  if (WiFi.status() != WL_CONNECTED) {
    return;
  }

  if (
    millis() - ultimoIntentoFirebase <
    INTERVALO_INICIO_FIREBASE
  ) {
    return;
  }

  ultimoIntentoFirebase = millis();

  if (!horaSincronizada) {
    horaSincronizada = sincronizarHora();

    if (!horaSincronizada) {
      return;
    }
  }

  configurarTLS();

  Serial.println();
  Serial.println(
    "Autenticando ESP32 en Firebase..."
  );

  initializeApp(
    aClient,
    app,
    getAuth(user_auth),
    authCallback,
    "authTask"
  );

  app.getApp<RealtimeDatabase>(
    Database
  );

  Database.url(
    FIREBASE_DATABASE_URL
  );

  firebaseConfigurado = true;

  Serial.println(
    "Firebase configurado. Esperando autenticacion..."
  );
}

// ======================================================
// AES-256-GCM - PRUEBA LOCAL DE CIFRADO E INTEGRIDAD
// ======================================================

void probarAES256() {

  Serial.println();
  Serial.println("==============================");
  Serial.println("PRUEBA AES-256-GCM");
  Serial.println("==============================");

  const unsigned char clave[32] = {
    0x00, 0x01, 0x02, 0x03,
    0x04, 0x05, 0x06, 0x07,
    0x08, 0x09, 0x0A, 0x0B,
    0x0C, 0x0D, 0x0E, 0x0F,
    0x10, 0x11, 0x12, 0x13,
    0x14, 0x15, 0x16, 0x17,
    0x18, 0x19, 0x1A, 0x1B,
    0x1C, 0x1D, 0x1E, 0x1F
  };

  const unsigned char iv[12] = {
    0x10, 0x20, 0x30, 0x40,
    0x50, 0x60, 0x70, 0x80,
    0x90, 0xA0, 0xB0, 0xC0
  };

  const char *texto = "PRUEBA_AES_256";
  size_t largo = strlen(texto);

  unsigned char cifrado[64] = {0};
  unsigned char descifrado[64] = {0};
  unsigned char tag[16] = {0};

  mbedtls_gcm_context ctx;
  mbedtls_gcm_init(&ctx);

  int resultado =
    mbedtls_gcm_setkey(
      &ctx,
      MBEDTLS_CIPHER_ID_AES,
      clave,
      256
    );

  if (resultado != 0) {
    Serial.print("ERROR configurando AES: ");
    Serial.println(resultado);
    mbedtls_gcm_free(&ctx);
    return;
  }

  resultado =
    mbedtls_gcm_crypt_and_tag(
      &ctx,
      MBEDTLS_GCM_ENCRYPT,
      largo,
      iv,
      sizeof(iv),
      nullptr,
      0,
      reinterpret_cast<const unsigned char *>(texto),
      cifrado,
      sizeof(tag),
      tag
    );

  if (resultado != 0) {
    Serial.print("ERROR cifrando AES: ");
    Serial.println(resultado);
    mbedtls_gcm_free(&ctx);
    return;
  }

  Serial.print("Texto original: ");
  Serial.println(texto);

  Serial.print("Texto cifrado: ");
  imprimirHex(cifrado, largo);

  Serial.print("TAG autenticacion: ");
  imprimirHex(tag, sizeof(tag));

  resultado =
    mbedtls_gcm_auth_decrypt(
      &ctx,
      largo,
      iv,
      sizeof(iv),
      nullptr,
      0,
      tag,
      sizeof(tag),
      cifrado,
      descifrado
    );

  if (resultado != 0) {
    Serial.print(
      "ERROR autenticando/descifrando AES: "
    );
    Serial.println(resultado);
    mbedtls_gcm_free(&ctx);
    return;
  }

  descifrado[largo] = '\0';

  Serial.print("Texto descifrado: ");
  Serial.println(
    reinterpret_cast<char *>(descifrado)
  );

  Serial.println("AES-256-GCM: OK");
  Serial.println("Integridad TAG: OK");

  // ------------------------------------------------------
  // PRUEBA DE ALTERACION
  // Cambia un byte del TAG. AES-GCM debe rechazarlo.
  // ------------------------------------------------------

  unsigned char tagAlterado[16];
  memcpy(tagAlterado, tag, sizeof(tagAlterado));

  tagAlterado[0] ^= 0x01;

  unsigned char salidaAlterada[64] = {0};

  int resultadoAlterado =
    mbedtls_gcm_auth_decrypt(
      &ctx,
      largo,
      iv,
      sizeof(iv),
      nullptr,
      0,
      tagAlterado,
      sizeof(tagAlterado),
      cifrado,
      salidaAlterada
    );

  if (resultadoAlterado != 0) {
    Serial.println(
      "PRUEBA INTEGRIDAD: mensaje alterado RECHAZADO"
    );
  } else {
    Serial.println(
      "PRUEBA INTEGRIDAD: ERROR, alteracion no detectada"
    );
  }

  mbedtls_gcm_free(&ctx);
}

// ======================================================
// BASE64
// ======================================================

bool decodificarBase64(
  const String &entrada,
  unsigned char *salida,
  size_t capacidad,
  size_t &largoSalida
) {

  int resultado =
    mbedtls_base64_decode(
      salida,
      capacidad,
      &largoSalida,
      reinterpret_cast<const unsigned char *>(
        entrada.c_str()
      ),
      entrada.length()
    );

  if (resultado != 0) {
    Serial.print("ERROR Base64: ");
    Serial.println(resultado);
    return false;
  }

  return true;
}

// ======================================================
// DESCIFRAR AES-256-GCM
// ======================================================

bool descifrarAES256GCM(
  const String &ivBase64,
  const String &datosBase64,
  const String &tagBase64,
  String &textoDescifrado
) {

  unsigned char clave[32];
  size_t largoClave = 0;

  if (
    !decodificarBase64(
      String(AES_KEY_BASE64),
      clave,
      sizeof(clave),
      largoClave
    )
  ) {
    Serial.println(
      "ERROR decodificando clave AES"
    );
    return false;
  }

  if (largoClave != 32) {
    Serial.print("ERROR: clave AES tiene ");
    Serial.print(largoClave);
    Serial.println(
      " bytes. Debe tener 32."
    );
    return false;
  }

  unsigned char iv[12];
  size_t largoIV = 0;

  if (
    !decodificarBase64(
      ivBase64,
      iv,
      sizeof(iv),
      largoIV
    )
  ) {
    Serial.println(
      "ERROR decodificando IV"
    );
    return false;
  }

  if (largoIV != 12) {
    Serial.println(
      "ERROR: IV AES-GCM invalido"
    );
    return false;
  }

  unsigned char tag[16];
  size_t largoTag = 0;

  if (
    !decodificarBase64(
      tagBase64,
      tag,
      sizeof(tag),
      largoTag
    )
  ) {
    Serial.println(
      "ERROR decodificando TAG"
    );
    return false;
  }

  if (largoTag != 16) {
    Serial.println(
      "ERROR: TAG AES-GCM invalido"
    );
    return false;
  }

  unsigned char cifrado[128];
  size_t largoCifrado = 0;

  if (
    !decodificarBase64(
      datosBase64,
      cifrado,
      sizeof(cifrado),
      largoCifrado
    )
  ) {
    Serial.println(
      "ERROR decodificando datos cifrados"
    );
    return false;
  }

  if (
    largoCifrado == 0 ||
    largoCifrado > 128
  ) {
    Serial.println(
      "ERROR: datos cifrados invalidos"
    );
    return false;
  }

  unsigned char descifrado[129] = {0};

  mbedtls_gcm_context ctx;
  mbedtls_gcm_init(&ctx);

  int resultado =
    mbedtls_gcm_setkey(
      &ctx,
      MBEDTLS_CIPHER_ID_AES,
      clave,
      256
    );

  if (resultado != 0) {
    Serial.print(
      "ERROR configurando AES: "
    );
    Serial.println(resultado);
    mbedtls_gcm_free(&ctx);
    return false;
  }

  resultado =
    mbedtls_gcm_auth_decrypt(
      &ctx,
      largoCifrado,
      iv,
      largoIV,
      nullptr,
      0,
      tag,
      largoTag,
      cifrado,
      descifrado
    );

  mbedtls_gcm_free(&ctx);

  if (resultado != 0) {
    Serial.println(
      "ERROR: TAG invalido o mensaje alterado"
    );
    return false;
  }

  descifrado[largoCifrado] = '\0';

  textoDescifrado =
    String(
      reinterpret_cast<char *>(
        descifrado
      )
    );

  return true;
}

// ======================================================
// FIREBASE - ERRORES
// ======================================================

void mostrarErrorFirebase(
  const String &operacion
) {

  if (aClient.lastError().code() != 0) {
    Serial.print(
      "Error Firebase - "
    );
    Serial.print(operacion);
    Serial.print(": ");

    Serial.println(
      aClient.lastError()
        .message()
        .c_str()
    );
  }
}

// ======================================================
// HARDWARE
// ======================================================

void aplicarActuadores() {

  digitalWrite(
    LED_AZUL,
    estadoLuz ? HIGH : LOW
  );

  digitalWrite(
    MOTOR_PIN,
    estadoVentilador ? HIGH : LOW
  );

  // Buzzer con logica invertida:
  // LOW = encendido / HIGH = apagado
  digitalWrite(
    BUZZER_PIN,
    estadoAlarma ? LOW : HIGH
  );
}

// ======================================================
// SENSORES - LECTURA LOCAL
// ======================================================

bool leerSensoresLocales(
  LecturaSensor &lectura
) {

  float temperatura =
    dht.readTemperature();

  float humedad =
    dht.readHumidity();

  if (
    isnan(temperatura) ||
    isnan(humedad)
  ) {
    Serial.println(
      "Error al leer DHT22"
    );

    sensoresValidos = false;
    return false;
  }

  int lecturaLDR =
    analogRead(LDR_PIN);

  int iluminacion =
    map(
      lecturaLDR,
      2600,
      3570,
      0,
      100
    );

  iluminacion =
    constrain(
      iluminacion,
      0,
      100
    );

  bool movimiento =
    digitalRead(PIR_PIN) == HIGH;

  temperaturaActual = temperatura;
  humedadActual = humedad;
  iluminacionActual = iluminacion;
  movimientoActual = movimiento;

  sensoresValidos = true;

  lectura.temperatura = temperatura;
  lectura.humedad = humedad;
  lectura.iluminacion = iluminacion;
  lectura.movimiento = movimiento;
  lectura.epoch = obtenerEpochSeguro();
  lectura.secuencia = ++secuenciaLecturas;

  Serial.println();
  Serial.println("===== SENSORES =====");

  Serial.print("Temperatura: ");
  Serial.print(temperaturaActual, 1);
  Serial.println(" °C");

  Serial.print("Humedad: ");
  Serial.print(humedadActual, 1);
  Serial.println(" %");

  Serial.print("Iluminacion: ");
  Serial.print(iluminacionActual);
  Serial.println(" %");

  Serial.print("Movimiento: ");
  Serial.println(
    movimientoActual ? "SI" : "NO"
  );

  return true;
}

// ======================================================
// BUFFER OFFLINE
// ======================================================

void guardarEnBufferOffline(
  const LecturaSensor &lectura
) {

  int posicion;

  if (
    cantidadBufferOffline <
    CAPACIDAD_BUFFER_OFFLINE
  ) {

    posicion =
      (
        inicioBufferOffline +
        cantidadBufferOffline
      ) %
      CAPACIDAD_BUFFER_OFFLINE;

    cantidadBufferOffline++;

  } else {

    // Buffer lleno: reemplazar la mas antigua.
    posicion = inicioBufferOffline;

    inicioBufferOffline =
      (
        inicioBufferOffline + 1
      ) %
      CAPACIDAD_BUFFER_OFFLINE;

    lecturasDescartadas++;
  }

  bufferOffline[posicion] = lectura;

  Serial.print(
    "Lectura guardada temporalmente. Buffer: "
  );

  Serial.print(cantidadBufferOffline);
  Serial.print("/");
  Serial.println(CAPACIDAD_BUFFER_OFFLINE);
}

void quitarPrimeraLecturaBuffer() {

  if (cantidadBufferOffline <= 0) {
    return;
  }

  inicioBufferOffline =
    (
      inicioBufferOffline + 1
    ) %
    CAPACIDAD_BUFFER_OFFLINE;

  cantidadBufferOffline--;
}

// ======================================================
// FIREBASE - PUBLICAR SENSORES
// ======================================================

bool publicarLecturaFirebase(
  const LecturaSensor &lectura
) {

  if (
    WiFi.status() != WL_CONNECTED ||
    !firebaseConfigurado ||
    !app.ready()
  ) {
    return false;
  }

  bool okTemperatura =
    Database.set<number_t>(
      aClient,
      "/sensores/temperatura",
      number_t(
        lectura.temperatura,
        1
      )
    );

  if (!okTemperatura) {
    mostrarErrorFirebase(
      "temperatura"
    );
    return false;
  }

  bool okHumedad =
    Database.set<number_t>(
      aClient,
      "/sensores/humedad",
      number_t(
        lectura.humedad,
        1
      )
    );

  if (!okHumedad) {
    mostrarErrorFirebase(
      "humedad"
    );
    return false;
  }

  bool okIluminacion =
    Database.set<int>(
      aClient,
      "/sensores/iluminacion",
      lectura.iluminacion
    );

  if (!okIluminacion) {
    mostrarErrorFirebase(
      "iluminacion"
    );
    return false;
  }

  bool okMovimiento =
    Database.set<bool>(
      aClient,
      "/sensores/movimiento",
      lectura.movimiento
    );

  if (!okMovimiento) {
    mostrarErrorFirebase(
      "movimiento"
    );
    return false;
  }

  Database.set<bool>(
    aClient,
    "/dispositivos/esp32/conectado",
    true
  );

  Database.set<object_t>(
    aClient,
    "/dispositivos/esp32/ultimaActividad",
    object_t(
      "{\".sv\":\"timestamp\"}"
    )
  );

  return true;
}

// ======================================================
// SINCRONIZAR UNA LECTURA DEL BUFFER
// ======================================================

void sincronizarBufferOffline() {

  if (cantidadBufferOffline <= 0) {
    return;
  }

  if (
    WiFi.status() != WL_CONNECTED ||
    !firebaseConfigurado ||
    !app.ready()
  ) {
    return;
  }

  if (
    millis() - ultimoSyncBuffer <
    INTERVALO_SYNC_BUFFER
  ) {
    return;
  }

  ultimoSyncBuffer = millis();

  const LecturaSensor &lectura =
    bufferOffline[inicioBufferOffline];

  String id =
    String(lectura.epoch) +
    "_" +
    String(lectura.secuencia);

  String base =
    "/sensores/historialOffline/" +
    id;

  bool ok = true;

  ok =
    ok &&
    Database.set<number_t>(
      aClient,
      base + "/temperatura",
      number_t(
        lectura.temperatura,
        1
      )
    );

  ok =
    ok &&
    Database.set<number_t>(
      aClient,
      base + "/humedad",
      number_t(
        lectura.humedad,
        1
      )
    );

  ok =
    ok &&
    Database.set<int>(
      aClient,
      base + "/iluminacion",
      lectura.iluminacion
    );

  ok =
    ok &&
    Database.set<bool>(
      aClient,
      base + "/movimiento",
      lectura.movimiento
    );

  ok =
    ok &&
    Database.set<int>(
      aClient,
      base + "/secuencia",
      static_cast<int>(
        lectura.secuencia
      )
    );

  if (ok) {

    quitarPrimeraLecturaBuffer();

    Database.set<int>(
      aClient,
      "/dispositivos/esp32/bufferPendiente",
      cantidadBufferOffline
    );

    Serial.print(
      "Lectura offline sincronizada. Pendientes: "
    );

    Serial.println(
      cantidadBufferOffline
    );

  } else {

    mostrarErrorFirebase(
      "sincronizar buffer offline"
    );
  }
}

// ======================================================
// ALARMA POR MOVIMIENTO
// ======================================================

void actualizarAlarmaMovimiento() {

  movimientoActual =
    digitalRead(PIR_PIN) == HIGH;

  // Si el Administrador deshabilitó la alarma,
  // el buzzer DEBE quedar apagado inmediatamente.
  if (!alarmaHabilitada) {

    estadoAlarma = false;
    inicioAlarma = 0;

    // Buzzer activo con lógica invertida: HIGH = apagado.
    digitalWrite(
      BUZZER_PIN,
      HIGH
    );

    movimientoAnterior =
      movimientoActual;

    return;
  }


  // Si la alarma está habilitada y aparece
  // un NUEVO movimiento, hacer sonar el buzzer.
  if (
    alarmaHabilitada &&
    movimientoActual &&
    !movimientoAnterior &&
    !estadoAlarma
  ) {

    estadoAlarma = true;

    inicioAlarma =
      millis();

    Serial.println(
      "MOVIMIENTO DETECTADO - ALARMA ACTIVADA"
    );

    aplicarActuadores();

    if (
      firebaseConfigurado &&
      app.ready()
    ) {

      Database.set<bool>(
        aClient,
        "/actuadores/alarma",
        true
      );
    }
  }


  // Apagar automáticamente después de 3 segundos.
  if (
    estadoAlarma &&
    (
      !alarmaHabilitada ||
      millis() - inicioAlarma >=
        DURACION_ALARMA
    )
  ) {

    estadoAlarma = false;

    aplicarActuadores();

    Serial.println(
      "ALARMA APAGADA AUTOMATICAMENTE"
    );

    if (
      firebaseConfigurado &&
      app.ready()
    ) {

      Database.set<bool>(
        aClient,
        "/actuadores/alarma",
        false
      );
    }
  }


  movimientoAnterior =
    movimientoActual;
}

// ======================================================
// CONTROL AUTOMATICO LOCAL
// ======================================================

void controlAutomaticoLocal() {

  // PIR se lee aqui tambien para no depender
  // del intervalo del DHT22.
  movimientoActual =
    digitalRead(PIR_PIN) == HIGH;

  if (sensoresValidos) {

    // Ventilador con histeresis.
    if (
      !estadoVentilador &&
      temperaturaActual >= TEMP_ENCENDER
    ) {
      estadoVentilador = true;
    }
    else if (
      estadoVentilador &&
      temperaturaActual <= TEMP_APAGAR
    ) {
      estadoVentilador = false;
    }

    // Luz con histeresis.
    if (
      !estadoLuz &&
      iluminacionActual < LUZ_ENCENDER
    ) {
      estadoLuz = true;
    }
    else if (
      estadoLuz &&
      iluminacionActual >= LUZ_APAGAR
    ) {
      estadoLuz = false;
    }
  }

  aplicarActuadores();
}

// ======================================================
// FIREBASE - ACTUADORES
// ======================================================

void guardarActuadoresFirebase() {

  if (
    WiFi.status() != WL_CONNECTED ||
    !firebaseConfigurado ||
    !app.ready()
  ) {
    return;
  }

  Database.set<bool>(
    aClient,
    "/actuadores/luz",
    estadoLuz
  );

  Database.set<bool>(
    aClient,
    "/actuadores/ventilador",
    estadoVentilador
  );

  Database.set<bool>(
    aClient,
    "/actuadores/alarma",
    estadoAlarma
  );
}

void actualizarActuadoresConFirebase() {

  if (
    WiFi.status() != WL_CONNECTED ||
    !firebaseConfigurado ||
    !app.ready()
  ) {

    // Continuidad local:
    // conserva el ultimo modo conocido.
    if (modoAutomatico) {
      controlAutomaticoLocal();
    } else {
      aplicarActuadores();
    }

    // La alarma sigue funcionando localmente aunque no haya Internet.
    actualizarAlarmaMovimiento();

    return;
  }

  bool nuevoModo =
    Database.get<bool>(
      aClient,
      "/actuadores/modoAutomatico"
    );

  if (
    aClient.lastError().code() == 0
  ) {
    modoAutomatico = nuevoModo;
  } else {
    mostrarErrorFirebase(
      "modoAutomatico"
    );
  }

  // Recupera el estado armado/desarmado de la alarma.
  bool nuevaAlarmaHabilitada =
    Database.get<bool>(
      aClient,
      "/actuadores/alarmaHabilitada"
    );

  if (
    aClient.lastError().code() == 0
  ) {
    alarmaHabilitada = nuevaAlarmaHabilitada;
  } else {
    mostrarErrorFirebase(
      "alarmaHabilitada"
    );
  }

  if (modoAutomatico) {

    controlAutomaticoLocal();
    guardarActuadoresFirebase();

  } else {

    aplicarActuadores();
  }

  actualizarAlarmaMovimiento();

  Serial.println(
    "===== ACTUADORES ====="
  );

  Serial.print("Modo: ");
  Serial.println(
    modoAutomatico
      ? "AUTOMATICO"
      : "MANUAL"
  );

  Serial.print("Luz: ");
  Serial.println(
    estadoLuz
      ? "ENCENDIDA"
      : "APAGADA"
  );

  Serial.print("Ventilador: ");
  Serial.println(
    estadoVentilador
      ? "ENCENDIDO"
      : "APAGADO"
  );

  Serial.print("Alarma habilitada: ");
  Serial.println(
    alarmaHabilitada
      ? "SI"
      : "NO"
  );

  Serial.print("Buzzer: ");
  Serial.println(
    estadoAlarma
      ? "SONANDO"
      : "APAGADO"
  );
}

// ======================================================
// LEER Y EJECUTAR COMANDO AES DESDE FIREBASE
// ======================================================

void leerComandoAES() {

  static uint64_t ultimoTimestampAES = 0;

  String ivBase64 =
    Database.get<String>(
      aClient,
      "/seguridad/comandoAES/iv"
    );

  if (aClient.lastError().code() != 0) {
    mostrarErrorFirebase(
      "leer IV AES"
    );
    return;
  }

  String datosBase64 =
    Database.get<String>(
      aClient,
      "/seguridad/comandoAES/datos"
    );

  if (aClient.lastError().code() != 0) {
    mostrarErrorFirebase(
      "leer datos AES"
    );
    return;
  }

  String tagBase64 =
    Database.get<String>(
      aClient,
      "/seguridad/comandoAES/tag"
    );

  if (aClient.lastError().code() != 0) {
    mostrarErrorFirebase(
      "leer TAG AES"
    );
    return;
  }

  double timestampFirebase =
    Database.get<double>(
      aClient,
      "/seguridad/comandoAES/timestamp"
    );

  if (aClient.lastError().code() != 0) {
    mostrarErrorFirebase(
      "leer timestamp AES"
    );
    return;
  }

  if (
    ivBase64.length() == 0 ||
    datosBase64.length() == 0 ||
    tagBase64.length() == 0 ||
    timestampFirebase <= 0
  ) {
    return;
  }

  uint64_t timestampAES =
    static_cast<uint64_t>(
      timestampFirebase
    );

  if (
    timestampAES <= ultimoTimestampAES
  ) {
    return;
  }

  uint64_t ahoraMs =
    static_cast<uint64_t>(
      time(nullptr)
    ) * 1000ULL;

  const uint64_t MAX_EDAD_COMANDO =
    15000ULL;

  const uint64_t TOLERANCIA_FUTURO =
    5000ULL;

  if (
    timestampAES >
    ahoraMs + TOLERANCIA_FUTURO
  ) {

    Serial.println(
      "Comando AES rechazado: timestamp futuro"
    );

    ultimoTimestampAES =
      timestampAES;

    return;
  }

  if (
    ahoraMs > timestampAES &&
    ahoraMs - timestampAES >
    MAX_EDAD_COMANDO
  ) {

    Serial.println(
      "Comando AES rechazado: comando antiguo"
    );

    ultimoTimestampAES =
      timestampAES;

    return;
  }

  String comandoDescifrado;

  bool correcto =
    descifrarAES256GCM(
      ivBase64,
      datosBase64,
      tagBase64,
      comandoDescifrado
    );

  if (!correcto) {

    Serial.println(
      "AES-256-GCM: ERROR"
    );

    ultimoTimestampAES =
      timestampAES;

    return;
  }

  Serial.println();
  Serial.println(
    "=============================="
  );
  Serial.println(
    "COMANDO AES NUEVO"
  );
  Serial.println(
    "=============================="
  );

  Serial.println(
    "TAG AES-GCM: OK"
  );

  Serial.print(
    "Comando descifrado: "
  );

  Serial.println(
    comandoDescifrado
  );

  // En modo AUTOMATICO se bloquea el control manual de
  // luz y ventilador, pero la alarma SIEMPRE puede
  // habilitarse o deshabilitarse desde la app.
  if (
    modoAutomatico &&
    comandoDescifrado != "ALARMA_ON" &&
    comandoDescifrado != "ALARMA_OFF"
  ) {

    Serial.println(
      "Comando AES ignorado: sistema en AUTOMATICO"
    );

    ultimoTimestampAES =
      timestampAES;

    return;
  }

  ultimoTimestampAES =
    timestampAES;

  bool comandoValido = true;
  String rutaActuador = "";
  bool nuevoEstadoActuador = false;

  if (
    comandoDescifrado == "LUZ_ON"
  ) {

    estadoLuz = true;
    rutaActuador =
      "/actuadores/luz";
    nuevoEstadoActuador = true;

    Serial.println(
      "COMANDO EJECUTADO: LUZ ENCENDIDA"
    );
  }
  else if (
    comandoDescifrado == "LUZ_OFF"
  ) {

    estadoLuz = false;
    rutaActuador =
      "/actuadores/luz";
    nuevoEstadoActuador = false;

    Serial.println(
      "COMANDO EJECUTADO: LUZ APAGADA"
    );
  }
  else if (
    comandoDescifrado == "VENTILADOR_ON"
  ) {

    estadoVentilador = true;
    rutaActuador =
      "/actuadores/ventilador";
    nuevoEstadoActuador = true;

    Serial.println(
      "COMANDO EJECUTADO: VENTILADOR ENCENDIDO"
    );
  }
  else if (
    comandoDescifrado == "VENTILADOR_OFF"
  ) {

    estadoVentilador = false;
    rutaActuador =
      "/actuadores/ventilador";
    nuevoEstadoActuador = false;

    Serial.println(
      "COMANDO EJECUTADO: VENTILADOR APAGADO"
    );
  }
  else if (
    comandoDescifrado == "ALARMA_ON"
  ) {

    // Arma el sistema. NO enciende el buzzer todavía.
    alarmaHabilitada = true;

    // Al armar, dejamos la alarma lista para detectar movimiento.
    // Si el PIR está en HIGH, se activará en el siguiente ciclo.
    movimientoAnterior = false;

    rutaActuador =
      "/actuadores/alarmaHabilitada";
    nuevoEstadoActuador = true;

    Serial.println(
      "ALARMA HABILITADA POR ADMINISTRADOR"
    );
  }
  else if (
    comandoDescifrado == "ALARMA_OFF"
  ) {

    // PRIORIDAD DE SEGURIDAD: desarmar y silenciar inmediatamente.
    alarmaHabilitada = false;
    estadoAlarma = false;
    inicioAlarma = 0;

    // Corte físico directo del buzzer activo en LOW.
    // HIGH = apagado.
    digitalWrite(
      BUZZER_PIN,
      HIGH
    );

    // Evita que el movimiento que ya estaba presente
    // se interprete como un nuevo flanco al desarmar.
    movimientoAnterior =
      digitalRead(PIR_PIN) == HIGH;

    rutaActuador =
      "/actuadores/alarmaHabilitada";
    nuevoEstadoActuador = false;

    // Mantiene sincronizado el estado momentáneo del buzzer.
    Database.set<bool>(
      aClient,
      "/actuadores/alarma",
      false
    );

    Serial.println(
      "ALARMA DESHABILITADA - BUZZER APAGADO"
    );
  }
  else {

    comandoValido = false;

    Serial.println(
      "ERROR: comando AES desconocido"
    );
  }

  if (comandoValido) {

    aplicarActuadores();

    Database.set<bool>(
      aClient,
      rutaActuador,
      nuevoEstadoActuador
    );

    Serial.println(
      "AES-256-GCM Android -> ESP32: OK"
    );
  }
}

// ======================================================
// CALLBACK FIREBASE
// ======================================================

void authCallback(
  AsyncResult &resultado
) {

  if (!resultado.isResult()) {
    return;
  }

  if (resultado.isEvent()) {

    Serial.print(
      "FIREBASE EVENTO: "
    );

    Serial.print(
      resultado.eventLog()
        .message()
        .c_str()
    );

    Serial.print(
      " | Codigo: "
    );

    Serial.println(
      resultado.eventLog()
        .code()
    );
  }

  if (resultado.isDebug()) {

    Serial.print(
      "FIREBASE DEBUG: "
    );

    Serial.println(
      resultado.debug()
        .c_str()
    );
  }

  if (resultado.isError()) {

    Serial.print(
      "FIREBASE ERROR: "
    );

    Serial.print(
      resultado.error()
        .message()
        .c_str()
    );

    Serial.print(
      " | Codigo: "
    );

    Serial.println(
      resultado.error()
        .code()
    );
  }
}

// ======================================================
// CALLBACK STREAM AES
// ======================================================

void streamAESCallback(
  AsyncResult &resultado
) {

  if (!resultado.isResult()) {
    return;
  }

  if (resultado.isError()) {

  String mensajeError =
    resultado.error()
      .message()
      .c_str();

  // Al perder Wi-Fi o reconstruir el stream,
  // FirebaseClient puede cancelar la conexión anterior.
  // Esto es esperado y NO debe iniciar un bucle
  // de creación de streams.
  if (
    mensajeError.indexOf(
      "operation was cancelled"
    ) >= 0
  ) {

    Serial.println(
      "STREAM AES: conexion anterior cerrada por reconexion"
    );

    return;
  }

  Serial.print(
    "STREAM AES ERROR: "
  );

  Serial.println(
    mensajeError
  );

  // Para errores reales permitimos
  // intentar abrir nuevamente el stream.
  streamAESIniciado = false;

  return;
}

  if (resultado.available()) {

    RealtimeDatabaseResult &stream =
      resultado.to<RealtimeDatabaseResult>();

    if (stream.isStream()) {

      Serial.println();
      Serial.println(
        ">>> CAMBIO AES RECIBIDO POR STREAM <<<"
      );

      Serial.print(
        "Evento: "
      );

      Serial.println(
        stream.event()
      );

      Serial.print(
        "Timestamp: "
      );

      Serial.println(
        stream.to<String>()
      );

      nuevoComandoAESStream = true;
    }
  }
}

// ======================================================
// STREAM AES
// ======================================================

void iniciarStreamAESSiCorresponde() {

  if (
    streamAESIniciado ||
    WiFi.status() != WL_CONNECTED ||
    !firebaseConfigurado ||
    !app.ready()
  ) {
    return;
  }

  streamAESIniciado = true;

  Serial.println();
  Serial.println(
    "Iniciando Stream AES..."
  );

  streamClient.setSSEFilters(
    "put,patch"
  );

  Database.get(
    streamClient,
    "/seguridad/comandoAES/timestamp",
    streamAESCallback,
    true,
    "streamAES"
  );

  Serial.println(
    "Stream AES configurado"
  );
}

// ======================================================
// SERIAL DE DIAGNOSTICO
// ======================================================
// No controla actuadores. Solo permite demostrar recepcion
// y envio Serial sin abrir un canal inseguro de control.
// Comandos:
//   PING
//   ESTADO
//   BUFFER
// ======================================================

void procesarSerialDiagnostico() {

  if (!Serial.available()) {
    return;
  }

  String comando =
    Serial.readStringUntil('\n');

  comando.trim();
  comando.toUpperCase();

  if (comando.length() == 0) {
    return;
  }

  Serial.print(
    "SERIAL RX: "
  );
  Serial.println(comando);

  if (comando == "PING") {

    Serial.println(
      "SERIAL TX: PONG"
    );

  } else if (
    comando == "BUFFER"
  ) {

    Serial.print(
      "SERIAL TX: BUFFER="
    );
    Serial.print(
      cantidadBufferOffline
    );
    Serial.print("/");
    Serial.print(
      CAPACIDAD_BUFFER_OFFLINE
    );
    Serial.print(
      " DESCARTADAS="
    );
    Serial.println(
      lecturasDescartadas
    );

  } else if (
    comando == "ESTADO"
  ) {

    Serial.println(
      "SERIAL TX: ESTADO"
    );

    Serial.print(
      "Modo="
    );
    Serial.println(
      modoAutomatico
        ? "AUTOMATICO"
        : "MANUAL"
    );

    Serial.print(
      "Temperatura="
    );
    Serial.println(
      temperaturaActual,
      1
    );

    Serial.print(
      "Iluminacion="
    );
    Serial.println(
      iluminacionActual
    );

    Serial.print(
      "Movimiento="
    );
    Serial.println(
      movimientoActual
        ? "SI"
        : "NO"
    );

  } else {

    Serial.println(
      "SERIAL TX: COMANDO NO RECONOCIDO"
    );
  }
}

// ======================================================
// SETUP
// ======================================================

void setup() {

  Serial.begin(115200);
  Serial.setTimeout(50);

  delay(500);

  Serial.println();
  Serial.println(
    "=============================="
  );
  Serial.println(
    "INICIANDO CASA INTELIGENTE"
  );
  Serial.println(
    "=============================="
  );

  // Sensores
  dht.begin();

  pinMode(
    PIR_PIN,
    INPUT
  );

  // Actuadores
  pinMode(
    LED_AZUL,
    OUTPUT
  );

  pinMode(
    MOTOR_PIN,
    OUTPUT
  );

  pinMode(
    BUZZER_PIN,
    OUTPUT
  );

  // Estado seguro inicial
  digitalWrite(
    LED_AZUL,
    LOW
  );

  digitalWrite(
    MOTOR_PIN,
    LOW
  );

  digitalWrite(
    BUZZER_PIN,
    HIGH
  );

  // Prueba criptografica local.
  probarAES256();

  // Wi-Fi intenta conectar, pero ya no bloquea
  // permanentemente el funcionamiento local.
  conectarWiFiInicial();

  // Si hay Internet se inicia Firebase.
  // Si no, loop() reintentara automaticamente.
  if (WiFi.status() == WL_CONNECTED) {
    ultimoIntentoFirebase =
      millis() -
      INTERVALO_INICIO_FIREBASE;

    intentarConfigurarFirebase();
  }

  Serial.println();
  Serial.println(
    "Sistema local iniciado."
  );

  Serial.println(
    "Comandos Serial: PING, ESTADO, BUFFER"
  );
}

// ======================================================
// LOOP
// ======================================================

void loop() {

  procesarSerialDiagnostico();

  // ------------------------------------------------------
  // Mantener lectura y control local SIEMPRE,
  // incluso sin Internet.
  // ------------------------------------------------------

  if (
    millis() - ultimoEnvioSensores >=
    INTERVALO_SENSORES
  ) {

    ultimoEnvioSensores =
      millis();

    LecturaSensor lectura;

    if (
      leerSensoresLocales(
        lectura
      )
    ) {

      bool enviada = false;

      if (
        WiFi.status() == WL_CONNECTED &&
        firebaseConfigurado &&
        app.ready()
      ) {

        enviada =
          publicarLecturaFirebase(
            lectura
          );
      }

      if (!enviada) {

        guardarEnBufferOffline(
          lectura
        );
      }
    }
  }

  if (
    millis() - ultimaLecturaActuadores >=
    INTERVALO_ACTUADORES
  ) {

    ultimaLecturaActuadores =
      millis();

    actualizarActuadoresConFirebase();
  }

  // ------------------------------------------------------
  // Reconexión de red.
  // ------------------------------------------------------

  mantenerWiFi();

  if (
    WiFi.status() == WL_CONNECTED &&
    !firebaseConfigurado
  ) {

    intentarConfigurarFirebase();
  }

  // Firebase solo se atiende despues de configurarlo.
  if (firebaseConfigurado) {
    app.loop();
  }

  // Si no hay Firebase listo, el control local ya
  // siguio funcionando arriba. No bloqueamos el loop.
  if (
    !firebaseConfigurado ||
    !app.ready()
  ) {

    delay(20);
    return;
  }

  // ------------------------------------------------------
  // Firebase listo.
  // ------------------------------------------------------

  iniciarStreamAESSiCorresponde();

  if (!firebaseIniciado) {

    firebaseIniciado = true;

    Serial.println();
    Serial.println(
      "=============================="
    );
    Serial.println(
      "Firebase conectado correctamente"
    );
    Serial.println(
      "=============================="
    );

    bool prueba =
      Database.set<int>(
        aClient,
        "/sensores/prueba",
        123
      );

    Serial.print(
      "Prueba escritura Firebase: "
    );

    if (prueba) {
      Serial.println("OK");
    } else {
      Serial.println("ERROR");
      mostrarErrorFirebase(
        "prueba"
      );
    }

    // Estado inicial seguro del proyecto.
    modoAutomatico = true;

    bool okModo =
      Database.set<bool>(
        aClient,
        "/actuadores/modoAutomatico",
        true
      );

    Serial.print(
      "Modo inicial: "
    );

    Serial.println(
      okModo
        ? "AUTOMATICO"
        : "ERROR"
    );

    Database.set<int>(
      aClient,
      "/dispositivos/esp32/bufferPendiente",
      cantidadBufferOffline
    );
  }

  // ------------------------------------------------------
  // Comando AES recibido por SSE.
  // Un solo bloque: se elimino el duplicado anterior.
  // ------------------------------------------------------

  if (nuevoComandoAESStream) {

    nuevoComandoAESStream = false;

    Serial.println(
      "Procesando comando recibido por STREAM"
    );

    leerComandoAES();
  }

  // ------------------------------------------------------
  // Recuperar datos acumulados durante la desconexion.
  // ------------------------------------------------------

  sincronizarBufferOffline();

  delay(20);
}
