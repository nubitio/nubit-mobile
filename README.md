# nubit-mobile

Lo transversal de las apps móviles de Nubit, en Kotlin Multiplatform (Android e iOS). Es la contraparte móvil de
[`nubit-symfony`](https://github.com/nubitio/nubit-symfony) y habla el contrato de `nubitio/admin-bundle`.

| Módulo | Qué trae |
| --- | --- |
| `core` | `Outcome`, `ApiError` (errores de API Platform), `Permissions`, `Money` en céntimos, `BusinessCalendar` (día de Lima) |
| `session` | `SessionManager`, `TenantPolicy`, almacenamiento cifrado (Android Keystore, Keychain) |
| `network` | `sessionHttpClient` (Ktor: token, sede, renovación, `X-Request-Id`, un tramo por petición), `Authenticator`, `apiCall`, `Connectivity` |
| `outbox` | `Outbox`: lo hecho sin conexión, guardado hasta que el servidor lo tiene, cifrado si la app lo pide |
| `telemetry` | `Tracer`, `Logger`, `ProductAnalytics`, `CrashReporter`, `Redactor`: las interfaces y lo que no depende de un proveedor |
| `telemetry-otlp` | `OtlpExporter`: trazas y registros por OTLP/HTTP (JSON) al backend de la empresa |
| `telemetry-posthog` | `PostHogSink`: eventos y pantallas a PostHog por su API HTTP |
| `config` | `RuntimeConfigSource` (configuración del negocio, con caché) y `AppControlGate` (versión mínima, mantenimiento) |
| `links` | `DeepLinks`: enlaces que respetan la empresa y esperan a la sesión |
| `push` | `PushRegistrar`: el teléfono registrado para la sesión; `PushMessage` |
| `security` | `DeviceCheck`, `DeviceCheckReporter`: lo que se sabe del teléfono, reportado sin bloquear |
| `security-takya` | Solo Android: `TakyaDeviceCheck` y `TakyaAttestor`, sobre [Takya](https://github.com/nubitio/takya) |
| `testing` | Dobles para las pruebas de la app: `MemorySecureStore`, `FakeBackend`, `MutableClock`, `memoryOutboxCipher` |
| `bom` | Una sola versión para todos los módulos |

`network` incluye a `session` y a `telemetry` (solo interfaces), y `session` a `core`. `outbox` solo incluye a `core`.
`config`, `push` y `security` incluyen a `network`; `links`, a `session`. Los dos exportadores de telemetría y
`security-takya` son opcionales: nada más depende de ellos. `testing` va solo en las pruebas.

Cada módulo se usa en `nubit-mobile-skeleton`, la app de partida para Android e iOS.

## Uso

```kotlin
val policy = TenantPolicy(setOf("erp.nubit.pe"))
val sessions = SessionManager(
    store = AndroidSecureStore(context),            // iOS: KeychainSecureStore("pe.nubit.app.session")
    policy = policy,
    cleaners = listOf(UserDataCleaner { database.clear() }),
)
val authenticator = Authenticator(sessions)
val client = sessionHttpClient(sessions)            // uno por app

sessions.restore()                                  // al abrir la app
authenticator.flushLogouts()                        // al volver al frente

val tenant = policy.fromSlug("acme") ?: return      // dominio no permitido
authenticator.signIn(tenant, user, password)

when (val answer = apiCall<List<ProductDto>> { client.get("api/products") }) {
    is Outcome.Success -> show(answer.value)
    is Outcome.Failure -> show(answer.error)        // Offline, Invalid(violations), Forbidden...
}
```

La navegación sigue a `sessions.state`: `Loading`, `SignedOut(reason)` o `SignedIn`.

Un backend con otras rutas las declara. Lency, que no renueva tokens:

```kotlin
AuthContract(loginPath = "api/auth", refreshPath = null, logoutPath = null)
```

Un backend que no sigue ese contrato dice cómo renueva los tokens y cómo lee sus errores. El inicio de sesión lo hace
la app y se lo entrega a `sessions.start`:

```kotlin
val identity = TokenRenewer { client, _, refreshToken ->
    // Pide tokens nuevos a quien los emitió y responde Renewed, Refused o Unavailable.
}
val client = sessionHttpClient(sessions, renewer = identity)

val errors = ApiErrorDecoder { status, body -> /* el ApiError de ese backend */ }
apiCall<List<ItemDto>>(errors) { client.get("api/items") }
```

Una app que todavía guarda la sesión por su cuenta puede usar solo la renovación, `HttpClient.refreshTokens(url, token)`,
que separa un rechazo del servidor (`Refused`) de no haber llegado a él (`Unavailable`). Así la usa `nubit-erp-app`.

### Sin conexión

```kotlin
val outbox = Outbox(BundledSQLiteDriver(), context.getDatabasePath("nubit_outbox.sqlite").path)   // uno por app
val scope = OutboxScope(tenant = session.tenant.origin, lane = userId)                             // o la sede

val loan = outbox.enqueue(scope, "loan", loanJson)
outbox.enqueue(scope, "payment", paymentJson, dependsOn = loan)

outbox.deliver(scope) { operation ->
    val answer = apiCall<CreatedDto> {
        client.post(pathOf(operation)) {
            header(IDEMPOTENCY_HEADER, operation.key)
            jsonBody(bodyOf(operation))                 // operation.dependencyResult: el id del préstamo
        }
    }
    when (answer) {
        is Outcome.Success -> Delivery.Delivered(result = answer.value.id)
        is Outcome.Failure -> Delivery.of(answer.error)
    }
}
```

Para que lo encolado no quede legible en el archivo, el outbox recibe un cifrado. La clave se crea en el teléfono y se
guarda en el almacenamiento seguro de la app:

```kotlin
val keys = AndroidSecureStore(context, "nubit_outbox_key")      // iOS: KeychainSecureStore("pe.nubit.app.outbox")
val cipher = DeviceOutboxCipher(read = { keys.read("key") }, write = { keys.write("key", it) })
val outbox = Outbox(BundledSQLiteDriver(), path, cipher = cipher)
```

Se puede activar en una app que ya tiene cosas encoladas: lo anterior se sigue enviando.

`OutboxRunner` lo repite con la app abierta; con la app cerrada, cada app usa su WorkManager. `observe(tenant)` da lo
pendiente y lo rechazado, para mostrarlo.

El backend tiene que respetar `Idempotency-Key` en cada ruta que se use así. Sin eso, una respuesta perdida puede
registrar dos veces lo mismo.

### Telemetría

Tres señales con tres destinos: trazas y registros para ingeniería, eventos para producto, caídas aparte.

```kotlin
val exporter = OtlpExporter(
    client = platformHttpClient(),
    scope = appScope,
    resource = mapOf("service.name" to "pe.nubit.app.android", "service.version" to "1.4.0"),
) {
    // A dónde y con qué sesión, preguntado en cada envío. Sin sesión el lote se descarta.
    sessions.current?.let {
        OtlpEndpoint("${it.tenant.origin}/api/telemetry", mapOf("Authorization" to "Bearer ${it.accessToken}"))
    }
}
val tracer = RecordingTracer(exporter)
val logger = ExportingLogger(exporter)
val client = sessionHttpClient(sessions, tracer = tracer, userAgent = "NubitApp/1.4.0 (android)")

tracer.trace("sale.close", mapOf("lines" to 3)) { span -> /* lo que dura */ }
exporter.flush()                                    // al pasar a segundo plano
```

El exportador escribe en `{url}/v1/traces` y `{url}/v1/logs`. No trae instrumentación automática: exporta el tramo de
cada petición y los bloques `trace { }`.

```kotlin
val analytics = ProductAnalytics(PostHogSink(platformHttpClient(), appScope, common = mapOf("app" to "android")), appScope)

runtime.config.value.analytics()?.let { analytics.start(it, userId) }   // después de iniciar sesión
analytics.setScreen("products")
analytics.reset()                                                       // al cerrar sesión
```

El proveedor, su clave y su host los dice el servidor (`telemetry.{provider,key,host,tenant}` en la configuración del
negocio). `PostHogSink` envía eventos y pantallas; las grabaciones de sesión necesitan el SDK nativo, que va en la app
detrás de `AnalyticsSink`. Lo mismo `CrashReporter`: la librería trae la interfaz.

### Configuración y control de la app

```kotlin
val runtime = RuntimeConfigSource(client, store)            // también es un limpiador de SessionManager
runtime.restore(session.tenant)                             // lo último que se supo, sin conexión
runtime.refresh(session)                                    // GET api/runtime-config
runtime.config.value.boolean("restaurant.table_management")

val gate = AppControlGate(
    app = InstalledApp("pe.nubit.app", "1.4.0", 140, "android"),
    sources = listOf(
        RuntimeConfigControl { runtime.config.value },      // lo que dice el servidor de la empresa
        AppStoreControl(platformHttpClient(), storeUrl),    // lo que dice la tienda de apps de Nubit
    ),
    store = store,
)
gate.restore()                                              // al abrir
gate.refresh()                                              // al abrir, al volver al frente, al volver la red
gate.state                                                  // Ok, UpdateAvailable, UpdateRequired o Maintenance
```

`RuntimeConfigControl` lee una convención dentro de la configuración del negocio:
`app.maintenance.{enabled,title,message}` y `app.minVersionCode.<plataforma>`. Las pantallas de mantenimiento y de
actualización son de la app, y van antes que cualquier otra, con o sin sesión.

### Enlaces y notificaciones

```kotlin
val routes = LinkRoutes<Destination>()
    .route("products/{id}") { params, _ -> params.getValue("id").toIntOrNull()?.let(Destination::Product) }
val links = DeepLinks(DeepLinkParser(policy, scheme = "nubitapp", pathPrefix = "app"), routes)

when (val decision = links.open(url, sessions.current)) {   // App Link, Universal Link, esquema propio o notificación
    is LinkDecision.Open -> navigate(decision.destination)
    LinkDecision.Wait -> Unit                               // nadie ha iniciado sesión: espera
    is LinkDecision.OtherTenant -> Unit                     // de otra empresa: la app pregunta o lo deja
    LinkDecision.Unknown -> Unit
}
links.resume(session)                                       // después de iniciar sesión: el que esperaba, una vez

val push = PushRegistrar(client, store, platform = "android", app = "pe.nubit.app")
push.register(session, PushToken(token, "fcm"))             // al iniciar sesión y cuando el token cambia
push.unregister(session)                                    // antes de cerrar sesión
PushMessage(data).link?.let { links.open(it, sessions.current) }
```

El token lo da el SDK de cada plataforma (FCM, APNs), en la app. `PushRegistrar` habla con
`POST api/push-devices` (`installationId`, `token`, `provider`, `platform`, `app`) y
`DELETE api/push-devices/{installationId}`.

### Seguridad del dispositivo

```kotlin
val check: DeviceCheck = TakyaDeviceCheck(context)          // security-takya, Android. En iOS: DeviceCheck.None
DeviceCheckReporter(check, tracer, logger).run()            // un tramo `device.check` y un aviso; no bloquea

Authenticator(
    sessions,
    AuthContract(noncePath = "api/auth/attestation/nonce"),
    attestor = TakyaAttestor(),                             // iOS: App Attest, escrito en Swift
)
```

`security` reporta; no reacciona. Qué pasa cuando Takya encuentra algo es su política (`report_only`, `callback`,
`fail_fast`), fijada en cada build con `takya protect`. En un build sin proteger no hay nada fijado: el chequeo da
`signature` y `dex` como hallazgos, y por eso no debe decidir nada.

Con un `noncePath`, el inicio de sesión pide un nonce al servidor, el teléfono lo atesta y el resultado viaja en
`attestation` junto a las credenciales. Un teléfono que no puede atestar inicia sesión sin ella: decide el servidor.

## Garantías

Cada una tiene su prueba; no se cambian sin cambiarla.

- El token y la sede solo viajan al servidor del tenant, y un tenant solo puede ser un subdominio HTTPS permitido.
- Sin conexión nadie pierde la sesión: solo la termina un rechazo del servidor (400, 401 o 403 al renovar).
- Con un `TokenRenewer` propio vale lo mismo: si falla o lanza, la sesión sigue; el token de acceso no sale del tenant
  y el de renovación va solo a donde ese renovador lo mande.
- Varias peticiones con el token vencido lo renuevan una sola vez.
- Una respuesta que llega después de cambiar de empresa se descarta.
- Cerrar sesión funciona sin conexión; el servidor se entera después.
- Lo encolado no se pierde: sale de la cola cuando el servidor lo tiene, o cuando una persona lo descarta.
- Cada operación lleva la misma clave en todos sus intentos, y solo se envía desde una sesión de su empresa y su carril.
- Un rechazo no detiene la cola: esperan solo las operaciones que dependen de la rechazada.
- Con un cifrado, el contenido de una operación, la respuesta del servidor y el motivo de un rechazo no se leen en el
  archivo, y lo sellado para una operación no abre en otra.
- Una operación que ya no se puede abrir (se perdió la clave, o alguien tocó el archivo) nunca se envía: queda
  rechazada como `Operation.UNREADABLE` hasta que una persona la descarte.
- Cada petición al servidor del tenant lleva su propio `X-Request-Id` y es un tramo, también cuando se renovó el
  token en medio. Ni ese identificador ni `traceparent` viajan a otro servidor.
- Un tramo lleva el método, la ruta sin identificadores y el estado; nunca la consulta ni el cuerpo.
- Un atributo cuya clave nombra a una persona o un secreto (`email`, `phone`, `token`, `dni`…) y un valor con forma de
  token no salen del teléfono; tampoco lo que un error cita de una respuesta.
- La telemetría nunca le cuesta a la app: sale en lotes, lo que no cabe descarta lo más viejo, y un envío que falla o
  se cuelga no detiene los siguientes. Sin sesión o sin destino, no se guarda nada.
- La analítica conoce a la persona por un identificador opaco, `<empresa>:<id>`, y descarta lo anterior a conocerla. Un
  proveedor que este build no trae no recibe nada. Al cerrar sesión no sale nada más, y quien sigue es otra persona.
- La app abre sin conexión con la última configuración de esa empresa; la de otra empresa nunca se aplica.
- Entre varias fuentes de control gana la más estricta, y una que no responde no bloquea a nadie. Una actualización
  obligatoria no se esquiva quedándose sin conexión; un mantenimiento no se recuerda.
- Un enlace solo es de la app si su servidor pasa por `TenantPolicy`. Uno de otra empresa nunca se abre con la sesión
  actual, y uno sin sesión espera al inicio de sesión y se entrega una sola vez.
- El teléfono se registra una vez por sesión y token; lo que el servidor no llegó a oír se vuelve a pedir.
- Lo que encuentra el chequeo del dispositivo se reporta y no bloquea; un chequeo que falla no rompe la app.
- Una atestación que falla, o un teléfono que no puede darla, no impide iniciar sesión: el servidor decide.
- La librería no escribe registros por su cuenta. Los cuerpos de las peticiones llevan datos personales: no los registres.

Lo que todavía no es una garantía: sin conexión, `PushRegistrar.unregister` no se encola (ya no hay sesión con la que
pedirlo). El cierre de sesión en el servidor tiene que dar de baja al teléfono.

## Qué entra aquí

Algo entra cuando **dos apps ya lo necesitan** y no depende de un producto. Los permisos concretos (`sales.void`), las
pantallas y los temas se quedan en cada app.

## Requisitos de la app

- Kotlin 2.4 o superior (la librería usa 2.5) y `minSdk` 25.
- Con `minSdk` menor a 26, *core library desugaring* activo: las fechas usan `java.time`.
- Excluir del respaldo de Android las preferencias `nubit_secure_store`; en otro teléfono no se pueden descifrar.

- El archivo de `outbox` no se borra al cerrar sesión ni al cambiar de empresa: va en el almacenamiento privado de la
  app. Sin un `OutboxCipher` guarda datos personales sin cifrar hasta que se entregan.
- La clave del cifrado de `outbox` tampoco se borra al cerrar sesión: sin ella lo encolado no se puede leer.
- `network` declara `ACCESS_NETWORK_STATE`, para `AndroidConnectivity`.
- `security-takya` trae el runtime de Takya, que está en otro repositorio Maven:
  `https://maven.pkg.github.com/nubitio/takya`, grupo `io.nubit.takya`, con el mismo token.

## Desarrollo

```bash
./gradlew testAndroidHostTest                    # pruebas en la JVM
./gradlew :session:connectedAndroidDeviceTest    # Keystore real, con un emulador
./gradlew iosSimulatorArm64Test                  # necesita Xcode
```

Compilar `security-takya` necesita un token de GitHub con `read:packages`: `gpr.user` y `gpr.key` en
`~/.gradle/gradle.properties`, o `GITHUB_ACTOR` y `GITHUB_TOKEN`.

Para probar un cambio dentro de una app sin publicar: `./gradlew --include-build ../nubit-mobile ...`, o
`./gradlew publishToMavenLocal` y el repositorio local en la app.

## Versiones

Semver. Un tag `vX.Y.Z` publica todos los módulos de la tabla como `io.nubit.mobile:<módulo>` en GitHub Packages. Para
consumirlo, la app necesita ese repositorio Maven y un token con `read:packages`.

Con el BOM la app nombra una sola versión:

```kotlin
implementation(project.dependencies.platform("io.nubit.mobile:bom:X.Y.Z"))
implementation("io.nubit.mobile:network")
implementation("io.nubit.mobile:outbox")
testImplementation("io.nubit.mobile:testing")
```
