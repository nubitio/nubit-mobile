# nubit-mobile

Lo transversal de las apps móviles de Nubit, en Kotlin Multiplatform (Android e iOS). Es la contraparte móvil de
[`nubit-symfony`](https://github.com/nubitio/nubit-symfony) y habla el contrato de `nubitio/admin-bundle`.

| Módulo | Qué trae |
| --- | --- |
| `core` | `Outcome`, `ApiError` (errores de API Platform), `Permissions`, `Money` en céntimos, `BusinessCalendar` (día de Lima) |
| `session` | `SessionManager`, `TenantPolicy`, almacenamiento cifrado (Android Keystore, Keychain) |
| `network` | `sessionHttpClient` (Ktor: token, sede, renovación), `Authenticator`, `apiCall` |

| `outbox` | `Outbox`: lo hecho sin conexión, guardado hasta que el servidor lo tiene |

`network` incluye a `session`, y `session` a `core`. `outbox` solo incluye a `core`.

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

`OutboxRunner` lo repite con la app abierta; con la app cerrada, cada app usa su WorkManager. `observe(tenant)` da lo
pendiente y lo rechazado, para mostrarlo.

El backend tiene que respetar `Idempotency-Key` en cada ruta que se use así. Sin eso, una respuesta perdida puede
registrar dos veces lo mismo.

## Garantías

Cada una tiene su prueba; no se cambian sin cambiarla.

- El token y la sede solo viajan al servidor del tenant, y un tenant solo puede ser un subdominio HTTPS permitido.
- Sin conexión nadie pierde la sesión: solo la termina un rechazo del servidor (400, 401 o 403 al renovar).
- Varias peticiones con el token vencido lo renuevan una sola vez.
- Una respuesta que llega después de cambiar de empresa se descarta.
- Cerrar sesión funciona sin conexión; el servidor se entera después.
- Lo encolado no se pierde: sale de la cola cuando el servidor lo tiene, o cuando una persona lo descarta.
- Cada operación lleva la misma clave en todos sus intentos, y solo se envía desde una sesión de su empresa y su carril.
- Un rechazo no detiene la cola: esperan solo las operaciones que dependen de la rechazada.
- La librería no escribe registros. Los cuerpos de las peticiones llevan datos personales: no los registres.

## Qué entra aquí

Algo entra cuando **dos apps ya lo necesitan** y no depende de un producto. Los permisos concretos (`sales.void`), las
pantallas y los temas se quedan en cada app.

## Requisitos de la app

- Kotlin 2.4 o superior (la librería usa 2.5) y `minSdk` 25.
- Con `minSdk` menor a 26, *core library desugaring* activo: las fechas usan `java.time`.
- Excluir del respaldo de Android las preferencias `nubit_secure_store`; en otro teléfono no se pueden descifrar.

- El archivo de `outbox` no se borra al cerrar sesión ni al cambiar de empresa, y guarda datos personales sin cifrar hasta
  que se entregan: va en el almacenamiento privado de la app.

## Desarrollo

```bash
./gradlew testAndroidHostTest                    # pruebas en la JVM
./gradlew :session:connectedAndroidDeviceTest    # Keystore real, con un emulador
./gradlew iosSimulatorArm64Test                  # necesita Xcode
```

Para probar un cambio dentro de una app sin publicar, en su `settings.gradle`: `includeBuild("../nubit-mobile")`.

## Versiones

Semver. Un tag `vX.Y.Z` publica `io.nubit.mobile:{core,session,network,outbox}` en GitHub Packages. Para consumirlo, la app
necesita ese repositorio Maven y un token con `read:packages`.
