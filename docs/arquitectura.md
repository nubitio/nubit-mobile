# Arquitectura de extremo a extremo

Estado: diseño aceptado el 2027-01-01, con las decisiones de la sección 9. Nada de lo marcado como «nuevo» está construido.

Este documento dice a dónde va `nubit-mobile`: qué módulos tendrá, cómo se conectan entre sí, con cada app y con el
backend, y en qué orden se construyen. El [README](../README.md) sigue siendo la referencia de uso de lo que ya existe.

## 1. Qué es

Tres entregables, no uno:

| Entregable | Qué es | Equivalente |
| --- | --- | --- |
| `nubit-mobile` | Módulos Kotlin Multiplatform con lo transversal de una app | `nubit-symfony`, `nubit-react` |
| BOM y catálogo de versiones | Una sola versión para todos los módulos y sus dependencias | — |
| `nubit-mobile-skeleton` | App mínima con todo conectado; el consumidor de referencia | `nubit-skeleton` |

### Para quién

| App | Plataformas | Relación con la librería |
| --- | --- | --- |
| App de captación en campo | Android e iOS | Primera app que nace sobre la librería y el skeleton; su backend no es `admin-bundle` |
| `nubit-erp-app` | Android e iOS | Usa `network` para renovar tokens. Pasar su sesión a `session` pide antes dos cosas de la librería (sección 8) |
| `lency-app` | Android | Usa `outbox`, `session` y `network` (los dos últimos, escritos y sin publicar) |

### Reglas, las de hoy más cuatro

1. Algo entra cuando dos apps ya lo necesitan y no depende de un producto. El skeleton no cuenta como app.
2. Cada garantía tiene su prueba; no se cambia sin cambiarla.
3. La librería no escribe registros ni decide nada de interfaz: pantallas, temas y navegación son de cada app.
4. **Nuevo.** Todo lo que toca a un proveedor (PostHog, OpenTelemetry, Firebase, Takya) es una interfaz con una
   implementación `None`; el SDK vive en un artefacto aparte que la app elige.
5. **Nuevo.** Los módulos reciben sus dependencias por constructor. La librería no impone contenedor de inyección; el
   skeleton usa Koin, como las dos apps.
6. **Nuevo.** Un módulo no entra sin que el skeleton lo use: así ninguno queda probado solo por sus propias pruebas,
   como hoy `session` y el `sessionHttpClient` completo.
7. **Nuevo.** Android e iOS desde el primer día: un módulo no entra con una sola plataforma, y sus pruebas corren en
   las dos. La única excepción es la integridad local de `security`, que Takya solo da en Android.

## 2. Mapa

```mermaid
graph TD
  subgraph App
    ui[Pantallas, navegación, tema]
    glue[Arranque e inyección]
  end
  subgraph nubit-mobile
    core
    telemetry --> core
    session --> core
    outbox --> core
    network --> session
    network --> telemetry
    config --> network
    push --> network
    links --> session
    security --> network
    security --> telemetry
  end
  subgraph Proveedores
    otel[telemetry-otlp]
    posthog[telemetry-posthog]
    takya[Takya runtime, Android]
  end
  subgraph Backend
    admin[admin-bundle]
    store[appstore]
  end
  glue --> network & config & push & links & security & outbox
  otel --> telemetry
  posthog --> telemetry
  security --> takya
  network --> admin
  config --> admin & store
  push --> admin
```

## 3. Módulos

| Módulo | Estado | Qué trae | De dónde sale |
| --- | --- | --- | --- |
| `core` | Hecho | `Outcome`, `ApiError`, `Permissions`, `Money`, `BusinessCalendar` | — |
| `session` | Hecho | `SessionManager`, `TenantPolicy`, almacenamiento cifrado | — |
| `network` | Hecho | Cliente con token, sede, renovación, `X-Request-Id` y trazas; `Authenticator`; `apiCall`; `Connectivity` | — |
| `outbox` | Hecho | Cola sin conexión con idempotencia, dependencias y cifrado | — |
| `telemetry` | Hecho | `Tracer`, `Logger`, `ProductAnalytics`, `CrashReporter`, limpieza de datos personales | `nubit-erp-app` (`util/telemetry`) |
| `telemetry-otlp` | Hecho | Trazas y registros por OTLP/HTTP a través del backend, escrito en común sobre Ktor | Sustituye a `Otel` y `ErpTelemetryExporters` del ERP, que son solo Android |
| `telemetry-posthog` | Hecho | Eventos y pantallas por la API HTTP de PostHog, en común | `nubit-erp-app` (`PostHogSink`) |
| `config` | Hecho | Configuración del negocio y control de la app (versión mínima, mantenimiento) | `nubit-erp-app` (`RuntimeConfigDto`, `feature/update`) |
| `push` | Hecho | Registro del teléfono atado a la sesión; mensaje entrante a enlace | `nubit-erp-app` (`VoidPushDevice`), generalizado |
| `links` | Hecho | Enlaces que esperan a la sesión y respetan la empresa | Ninguna app lo tenía |
| `security` | Hecho | Señales del dispositivo, reportadas sin bloquear | — |
| `security-takya` | Hecho, solo Android | Integridad y atestación de clave sobre Takya | Takya |
| `testing` | Hecho | Dobles publicados: almacén en memoria, servidor simulado, reloj | Pruebas de la propia librería |
| `bom` | Hecho | Una versión para todos | — |

### Lo que crece en `network`

- **Cabeceras de cliente.** Viajan `Authorization`, la sede, `X-Client-Type`, `X-Request-Id`, `traceparent` y, si la
  app lo da, un `User-Agent` con app, versión y sistema.
- **Trazas.** `sessionHttpClient(sessions, tracer = Tracer.None)`: cada petición es un tramo con el método, la ruta sin
  identificadores y el estado; nunca el cuerpo ni la cadena de consulta. Por eso `network` depende de `telemetry`, que
  son solo interfaces.
- **Conexión.** `Connectivity`, un `StateFlow` de en línea o sin conexión (`AndroidConnectivity`, `IosConnectivity`), y
  `whenBack { }` para lo que se repite cuando la red vuelve: entregar el `outbox`, volver a pedir el control de la app.
- **Atestación.** `DeviceAttestor` y `AuthContract.noncePath`, opcionales; ver `security`.

### `telemetry`

Tres cosas distintas con tres destinos, como ya las separa el ERP:

| Señal | Para quién | Interfaz | Destino en el ERP hoy |
| --- | --- | --- | --- |
| Trazas y registros | Ingeniería | `Tracer.trace { }`, `Logger` | SigNoz, pasando por el backend del negocio |
| Eventos, pantallas, grabaciones | Producto y soporte | `ProductAnalytics`, `AnalyticsSink` | PostHog |
| Caídas | Ingeniería | `CrashReporter` | Crashlytics |

El vocabulario de eventos (`SaleCompleted`, `CashOpened`) es de cada app; la librería trae el conducto. La persona es
`<empresa>:<id de usuario>`: ni nombre ni correo salen del teléfono. El proveedor y su clave los elige el servidor.

`telemetry-otlp` no lleva credenciales: exporta al backend de la empresa con la sesión que la app ya tiene, y sin sesión
descarta el lote. Recibe la sesión como una función, así que no depende de `session`.

El ERP exporta hoy con el SDK de OpenTelemetry para Java, que no existe en iOS. Para no mantener dos implementaciones,
`telemetry-otlp` es un exportador propio y pequeño en código común: lotes y descarte, sobre el cliente Ktor. Cubre lo
que la librería emite (un tramo por petición y los bloques `trace { }`); no trae instrumentación automática. Un lote
que no llega se descarta, no se reintenta: la telemetría no debe acumularse en el teléfono.

Escribe OTLP en **JSON**, que el protocolo define junto al protobuf del SDK de Java. Quien recibe tiene que aceptar
`application/json`: la ruta de `admin-bundle` lo hace, y la del ERP, que nació solo con protobuf, acepta los dos
(sección 5).

`telemetry-posthog` también es común: habla con `/batch/` de PostHog por HTTP, sin SDK. Así iOS tiene eventos y
pantallas desde el primer día. Las grabaciones de sesión sí necesitan el SDK nativo de cada plataforma: quedan en la
app, detrás de `AnalyticsSink`, hasta que dos apps las pidan. `CrashReporter` es solo la interfaz, por la misma razón.

### `config`

Dos alcances que no se mezclan:

- **Del negocio**, después de iniciar sesión: `RuntimeConfigSource` pide `GET api/runtime-config`, guarda la última
  respuesta de esa empresa para abrir sin conexión y la expone como `StateFlow`. La forma es de cada app (JSON libre en
  el backend); la librería trae la carga, la caché, la lectura por ruta (`boolean("restaurant.table_management")`) y los
  ajustes de analítica (`telemetry.{provider,key,host,tenant}`).
- **De la app**, antes de iniciar sesión y para todas las empresas: `AppControlGate`, con estados `Ok`,
  `UpdateAvailable`, `UpdateRequired` y `Maintenance`. Junta varias fuentes y se queda con la más estricta:
  - `AppStoreControl`, el `update-check` de la appstore propia. Manda la plataforma: en Android responde con sus
    releases, en iOS con lo que está en el App Store (la dirección de la actualización es su página ahí), y en las
    dos con el mantenimiento de la app, que cierra todos los teléfonos sin esperar a que alguien inicie sesión;
  - `RuntimeConfigControl`, una convención dentro de la configuración del negocio:
    `app.maintenance.{enabled,title,message}` y `app.minVersionCode.<plataforma>`. Es el control por empresa, y el
    único para una app que no está en la appstore; solo responde con sesión.

  Una actualización obligatoria se recuerda para esa versión, así no se esquiva sin conexión; un mantenimiento no se
  recuerda. Instalar (Play, App Store o APK directo) se queda en la app hasta que dos lo necesiten.

### `push`

`PushRegistrar` registra el teléfono para la sesión, lo vuelve a registrar cuando el token o la sesión cambian y lo da
de baja antes de cerrarla. Cada instalación tiene un identificador propio, que sobrevive al cambio de token y de
persona. El token (FCM, APNs) lo obtiene la app y se lo pasa. Un mensaje entrante trae su enlace y pasa por `links`.

A diferencia del diseño original, la baja **no** se encola sin conexión: cuando se puede enviar ya no hay sesión con
la que autenticarla. El cierre de sesión en el servidor, que sí se encola, tiene que dar de baja al teléfono.

### `links`

La parte que vale la pena compartir no es navegar, sino decidir si se puede:

1. Un enlace, venga de un App Link o de una notificación, se convierte en un destino que la app define.
2. Si no hay sesión, espera al inicio de sesión y se entrega después.
3. Si es de otra empresa, no se abre con la sesión actual: la app pregunta o lo descarta.
4. El host del enlace pasa por `TenantPolicy`, igual que un inicio de sesión.

La app recibe el destino y navega con lo suyo.

### `security`

Opcional. Ningún otro módulo depende de él ni de Takya. Son dos módulos:

- `security`, común: `DeviceCheck` da `DeviceSignals(trusted, findings)` y `DeviceCheckReporter` lo manda por
  `telemetry` (un tramo `device.check` y un aviso). No bloquea nada y un chequeo que falla no rompe la app.
- `security-takya`, solo Android: `TakyaDeviceCheck` traduce `TakyaIntegrity.check`, y `TakyaAttestor` implementa el
  `DeviceAttestor` de `network` con la atestación de clave de Android.

La política (`report_only`, `callback`, `fail_fast`) se fija por build con `takya protect`. En un build sin proteger
Takya no tiene contra qué comparar y da `signature` y `dex` como hallazgos: por eso el módulo reporta y no decide.

La atestación: con `AuthContract.noncePath`, el inicio de sesión pide un nonce, el teléfono genera la cadena en su
hardware y la adjunta a las credenciales en `attestation: {nonce, platform, statement}`. El servidor decide; un
teléfono que no puede atestar inicia sesión sin ella.

En iOS una app no puede examinar el teléfono: no hay integridad local, y `DeviceCheck.None` es lo correcto. La
atestación sí tiene equivalente, App Attest, con el mismo `DeviceAttestor` y el mismo nonce; se escribe en Swift en la
app y el backend la verifica con otro formato. Las defensas de pantalla de Takya son de interfaz y las llama cada app.

### Android e iOS, módulo por módulo

| Módulo | Android | iOS | Dónde vive lo de iOS |
| --- | --- | --- | --- |
| `session` | Keystore | Keychain | Librería (hecho) |
| `network` | OkHttp; `ConnectivityManager` | Darwin; `NWPathMonitor` | Librería |
| `outbox` | SQLite incluido; WorkManager en la app | SQLite incluido; `BGTaskScheduler` en la app | Librería; el segundo plano, en la app |
| `telemetry-otlp` | Común | Común | Librería |
| `telemetry-posthog` | Común (HTTP) | Común (HTTP) | Librería; las grabaciones, con el SDK nativo en la app |
| Caídas | Crashlytics | Crashlytics | En la app, detrás de `CrashReporter` |
| `config` | Play o APK directo | App Store | La consulta, en la librería; instalar, en la app |
| `push` | FCM | APNs | El token llega en Swift y se pasa a `PushRegistrar` |
| `links` | App Links | Universal Links | La URL llega en Swift y se pasa a `links` |
| `security` | Takya: integridad y atestación (`security-takya`) | App Attest: solo atestación | Android, en la librería; App Attest, en Swift en la app |

Una librería Kotlin no publica código Swift. Donde iOS necesita un SDK nativo, la librería define la interfaz y el
skeleton trae el archivo Swift que la implementa, como hace hoy el ERP con `FirebaseHost.swift`.

El skeleton sigue la forma del ERP: interfaz en Compose Multiplatform dentro del módulo compartido, navegación con
Navigation 3, Koin, un framework estático y el proyecto de Xcode generado desde `project.yml`.

## 4. Flujos

### Arranque

Como lo hace el skeleton (`AppStart`):

1. `AppControlGate.restore()`: un bloqueo ya conocido tapa todo lo demás antes de preguntar a nadie.
2. `sessions.restore()`. Mientras tanto, la navegación muestra la pantalla de carga.
3. `AppControlGate.refresh()`. `UpdateRequired` o `Maintenance` tapan todo lo demás, con o sin sesión.
4. Sin sesión: inicio de sesión. Con sesión: sigue.
5. `config` entrega la configuración guardada y la refresca; con ella se vuelve a preguntar el control.
6. `ProductAnalytics.start` con la persona y el proveedor que indicó el servidor.
7. `PushRegistrar` registra el teléfono; `OutboxRunner` empieza a entregar.
8. El chequeo del dispositivo corre una vez por proceso y ya con sesión: sin ella su reporte no tiene a dónde ir.
9. Si había un enlace esperando, se entrega.

Al volver al frente y al volver la red se repiten la entrega del `outbox` y el control de la app. Al pasar a segundo
plano se envía lo que la telemetría tenga en memoria.

### Una petición

1. `apiCall { client.get(...) }` sale con token, sede, `X-Request-Id` y `traceparent`, dentro de un tramo.
2. Un 401 renueva el token una sola vez, aunque fallen varias peticiones juntas, y repite.
3. Si la renovación la rechaza el servidor, la sesión termina con `Expired`; si no hubo conexión, la sesión sigue.
4. La respuesta vuelve como `Outcome`; un error, como `ApiError` (`Offline`, `Invalid(violations)`, `Forbidden`).
5. El backend registra la misma traza, así que un fallo se sigue del teléfono a la base de datos.

### Sin conexión

`outbox.enqueue` guarda la operación con su clave; `deliver` la envía con `Idempotency-Key` cuando hay sesión de la
misma empresa y carril; lo rechazado queda visible hasta que una persona lo descarta.

### Cierre de sesión

Local y al instante, aunque no haya conexión. Antes, con conexión, la app da de baja al teléfono. Corren los
limpiadores (la configuración guardada, lo que se sabe del registro del teléfono), `ProductAnalytics.reset()` deja a la
siguiente persona como alguien nuevo, y la revocación del token queda encolada hasta que el servidor la reciba. Lo
pendiente en `outbox` no se borra.

## 5. Contrato con el backend

| Necesidad | Lo que la librería habla | Dónde existe | Falta |
| --- | --- | --- | --- |
| Iniciar, renovar y cerrar sesión | `api/auth/{login,refresh,logout}` | `admin-bundle` | — |
| Errores | `application/problem+json` con `violations` | `platform`, `api-platform` | — |
| Configuración del negocio | `GET api/runtime-config`, u otra ruta (`RuntimeConfigSource(path = …)`) | `admin-bundle` (opcional). El ERP tiene la suya, `api/tenant/runtime-config` | — |
| Control de la app por empresa | `app.maintenance.*` y `app.minVersionCode.*` dentro de esa configuración | No existe | Es una convención nueva: cada backend la incluye si la quiere |
| Correlación | `X-Request-Id`, `traceparent` | `tenant-bundle` lee el primero; la traza HTTP de `platform` continúa la del teléfono, con una prueba sobre el propagador W3C escrita y sin publicar | Verlo de punta a punta en un colector |
| Idempotencia | `Idempotency-Key`; la misma clave recibe la primera respuesta, `409` con `Retry-After` mientras esa sigue en curso y `422` si llega con otro cuerpo | `api-platform` y `admin-bundle` (`nubit_admin.idempotency`), escrito y sin publicar | Publicarlo. Solo guarda respuestas 2xx |
| Recepción de telemetría | `POST api/telemetry/v1/{traces,logs}`, OTLP en JSON | `admin-bundle` (`nubit_admin.client_telemetry`), escrito y sin publicar: reenvía a un colector OTLP. El ERP tiene la suya, que acepta protobuf y, escrito y sin publicar, JSON | Publicarlos |
| Registro de teléfonos | `POST api/push-devices` con `installationId`, `token`, `provider`, `platform`, `app`; `DELETE api/push-devices/{installationId}` | `admin-bundle` (`nubit_admin.push_devices`), escrito y sin publicar | Publicarlo. Quien cierra sesión sin conexión sigue registrado hasta que alguien se registre en ese teléfono o el servidor lo purgue. El envío es de cada backend |
| Versión y mantenimiento de la app | `GET api/v1/update-check/{paquete}` con `platform`; la respuesta puede traer `maintenance.{enabled,title,message}` | appstore. Mantenimiento e iOS, escritos y sin publicar | Publicarlo. En iOS la versión vigente se escribe a mano en la appstore: no la lee del App Store |
| Atestación | `POST <noncePath>` da `{"nonce"}`; el inicio de sesión lleva `attestation` | `admin-bundle` (`nubit_admin.device_attestation`, `api/auth/attestation-nonce`), escrito y sin publicar: verifica con `takya verify-attestation` | Publicarlo y probarlo con un teléfono real. App Attest aparte |

Lo que dice la columna "Falta" no está hecho. "Escrito y sin publicar" quiere decir que está en una rama de su
repositorio (`nubit-symfony`, la appstore, el ERP) con sus pruebas, pero en ninguna versión publicada ni desplegada.
La librería y el skeleton se probaron contra un servidor de prueba que habla este contrato, no contra esos backends.

La librería habla por defecto el contrato de `admin-bundle`, pero no obliga a él. Un backend distinto se conecta por
tres puntos:

| Punto | Qué cambia | Sin él |
| --- | --- | --- |
| `AuthContract` | Las rutas de un backend que sí sigue el contrato | Las de `admin-bundle` |
| `TokenRenewer` | Cómo se renuevan los tokens: otro servidor, otro formato | La ruta de renovación del contrato |
| `ApiErrorDecoder` | Cómo una respuesta de error se vuelve un `ApiError` | RFC 7807 y Hydra |

Iniciar y cerrar sesión contra otro proveedor, como un servidor de identidad con OAuth 2, se escribe en la app con lo
que `SessionManager` ya expone (`start`, `signOut`, `flushLogouts`). Sube a la librería cuando una segunda app lo pida.

Con un `TokenRenewer` propio, el token de acceso sigue viajando solo al servidor de la empresa; el de renovación va a
donde ese renovador lo mande, que debe ser quien lo emitió.

## 6. Qué se queda en cada app

Pantallas, tema y sistema de diseño; el grafo de navegación; el contenedor de inyección; los permisos concretos
(`sales.void`); el vocabulario de eventos; la base de datos local; impresión, Bluetooth y todo lo de un producto.

## 7. Garantías

Las de cada módulo están en el README, cada una con su prueba. Dos del diseño original quedaron distintas:

- **push.** "Al cerrar sesión el teléfono deja de recibir lo de esa persona, aunque no haya conexión" no la puede dar
  la app sola: depende de que el cierre de sesión del servidor dé de baja al teléfono (sección 5).
- **security.** "Un build sin proteger no da señal" no es así: Takya sí da hallazgos en un build sin proteger. Lo que
  se garantiza es que el módulo reporta y nunca bloquea ni falla.

## 8. Orden

| Fase | Qué | Estado |
| --- | --- | --- |
| 1 | Puntos de ajuste de backend en `network`; cifrado de `outbox`; skeleton en Android e iOS; `testing`; BOM | Hecho |
| 2 | `telemetry`, `telemetry-otlp`, `telemetry-posthog`; trazas en `network` | Hecho |
| 3 | `config` | Hecho |
| 4 | Lency pasa a `session` y `network`; el ERP, a `session` | Escritos y sin publicar: Lency sobre la versión 0.2.0, el ERP sobre la 0.3.0 |
| 5 | `push` y `links` | Hecho en la librería y el skeleton; la ruta de teléfonos en `admin-bundle`, escrita y sin publicar |
| 6 | `security` | Hecho en la librería y el skeleton; la verificación en el servidor (`admin-bundle`), escrita y sin publicar |

`push`, `links` y `security` se escribieron antes de tener dos apps que los pidan, porque la primera app
multiplataforma nace sobre el skeleton y los necesita desde el inicio. Su contrato con el backend (sección 5) es una
propuesta hasta que un backend lo implemente: puede cambiar.

### La fase 4 en cada app

**Lency.** Su sesión la guarda `SessionManager`: la empresa y el token son un solo valor cifrado, y el token que
guardó una versión anterior se traslada la primera vez que se pide. Sus llamadas van por `sessionHttpClient`, con las
mismas interfaces de servicio y los mismos modelos, de modo que ni los repositorios ni la cola cambian. Este backend
inicia sesión en `api/auth` y no renueva ni revoca (`AuthContract(loginPath = "api/auth", refreshPath = null,
logoutPath = null)`), así que lo que cambia para quien usa la app es una sola cosa: un token que el servidor rechaza
deja de guardarse, la sincronización en segundo plano se detiene y el siguiente arranque pide iniciar sesión. Lo
registrado en el teléfono y lo que espera en la cola se conserva. El motor de Ktor trae OkHttp 5.

**ERP.** Sus tokens los guarda `SessionManager`: un solo valor cifrado, atado al servidor que los emitió, en lugar de
dos claves sueltas. Los que guardó una versión anterior se trasladan al abrir. Para eso entraron dos cosas en
`session`, cada una con su prueba:

- `TenantPolicy(anyHostInDevelopment = true)`: en un build de desarrollo vale cualquier servidor HTTPS y el `http` de
  la propia máquina con cualquier puerto. La app lo activa solo en sus builds de desarrollo.
- `SessionManager.moveTenant`: cuando el servidor de una empresa cambia de dirección, la sesión guardada y los cierres
  de sesión pendientes se mudan con él. Se llama antes de `restore()`, que descartaría una sesión cuya dirección ya
  no se acepta. Una mudanza hacia donde la app no puede ir se ignora.

El alcance es el acordado, `session` y nada más: su cliente HTTP y su renovación de tokens siguen siendo los suyos, y
ahora leen y escriben los tokens a través de la sesión. Tres cosas quedan como estaban, a propósito:

- La cola de revocaciones pendientes del ERP sigue siendo la suya: al terminar una sesión usa `expire()` y no
  `signOut()`, para no revocar dos veces.
- "Hay alguien dentro" sigue siendo una preferencia aparte de los tokens, como antes.
- Una caja que apunta a un servidor fuera de los dominios aceptados, en un build de publicación, no puede tener
  sesión en la librería: sus tokens siguen en las claves de antes. No se le cierra la sesión.

Los tokens solo se entregan cuando la empresa elegida es la que los emitió.

Lo que sigue, fuera de este repositorio: publicar lo escrito (sección 5 y esta fase) y, con ello, probar contra los
backends reales lo que hasta ahora se probó contra un servidor de prueba. En el skeleton ya están la entrega del
`outbox` con la app cerrada (WorkManager, `BGTaskScheduler`), `takya protect` en el build de publicación, la
atestación en el inicio de sesión, y Crashlytics, FCM y APNs detrás de las interfaces de la librería; lo que le falta
está en su README.

El plugin de Gradle de Takya 1.1.0 no trae las sumas del CLI 1.1.0 y se niega a bajarlo: mientras no se republique,
una app le pasa el CLI ya descargado y comprobado (`localBinaryPath`), como hace el skeleton.

## 9. Decisiones

### Tomadas el 2027-01-01

1. **iOS desde el inicio.** La librería y el skeleton salen para Android e iOS; la primera app que nace sobre ellos es
   multiplataforma.
2. **La recepción de telemetría y el registro de teléfonos van en `admin-bundle`**, opcionales, como `runtime_config`.
3. **El control de la app lo da la appstore propia**, que ya marca versiones obligatorias. Firebase Remote Config queda
   como segunda implementación.
4. **La idempotencia va en `api-platform`.** Sin ella, `outbox` solo es seguro en los backends que la escribieron a mano.
5. **TOTP en móvil queda fuera** hasta que una app lo pida.
6. **La librería no impone un backend.** La primera app multiplataforma habla con uno que autentica con OAuth 2 contra
   un servidor de identidad. No se cambia ese backend para que imite a `admin-bundle`: `network` gana `TokenRenewer`
   y `ApiErrorDecoder`, y el inicio de sesión con ese proveedor se escribe en la app (sección 5).
7. **El cifrado de `outbox` sube a la fase 1.** Esa app guarda datos personales de terceros mientras no hay conexión.
   Se cifra el contenido de cada operación, no la base entera: el driver de SQLite no cambia y una app sin cifrado
   sigue igual. La clave vive en el almacenamiento seguro de la app; AES-GCM en Android y AES-CBC con HMAC en iOS,
   donde AES-GCM no se alcanza desde Kotlin.
   La atestación se queda al final; Takya entra en `report_only` desde el primer build de release de Android.

### Resueltas sin decisión

- **Dónde se prueba iOS.** En local y en CI (`macos-26`). Si Xcode no es la herramienta activa del sistema, cada
  comando lo nombra: `DEVELOPER_DIR=<ruta de Xcode.app>/Contents/Developer ./gradlew iosSimulatorArm64Test`.
