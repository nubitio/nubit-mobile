# nubit-mobile

Lo transversal de las apps móviles de Nubit, en Kotlin Multiplatform (Android e iOS). Es la contraparte móvil de
[`nubit-symfony`](https://github.com/nubitio/nubit-symfony) y habla el contrato de `nubitio/admin-bundle`.

| Módulo | Qué trae |
| --- | --- |
| `core` | `Outcome`, `ApiError` (errores de API Platform), `Permissions`, `Money` en céntimos, `BusinessCalendar` (día de Lima) |
| `session` | `SessionManager`, `TenantPolicy`, almacenamiento cifrado (Android Keystore, Keychain) |
| `network` | `sessionHttpClient` (Ktor: token, sede, renovación), `Authenticator`, `apiCall` |

`network` incluye a `session`, y `session` a `core`.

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

## Garantías

Cada una tiene su prueba; no se cambian sin cambiarla.

- El token y la sede solo viajan al servidor del tenant, y un tenant solo puede ser un subdominio HTTPS permitido.
- Sin conexión nadie pierde la sesión: solo la termina un rechazo del servidor (400, 401 o 403 al renovar).
- Varias peticiones con el token vencido lo renuevan una sola vez.
- Una respuesta que llega después de cambiar de empresa se descarta.
- Cerrar sesión funciona sin conexión; el servidor se entera después.
- La librería no escribe registros. Los cuerpos de las peticiones llevan datos personales: no los registres.

## Qué entra aquí

Algo entra cuando **dos apps ya lo necesitan** y no depende de un producto. Los permisos concretos (`sales.void`), las
pantallas y los temas se quedan en cada app.

## Requisitos de la app

- Kotlin 2.4 o superior (la librería usa 2.5) y `minSdk` 25.
- Con `minSdk` menor a 26, *core library desugaring* activo: las fechas usan `java.time`.
- Excluir del respaldo de Android las preferencias `nubit_secure_store`; en otro teléfono no se pueden descifrar.

## Desarrollo

```bash
./gradlew testAndroidHostTest                    # pruebas en la JVM
./gradlew :session:connectedAndroidDeviceTest    # Keystore real, con un emulador
./gradlew iosSimulatorArm64Test                  # necesita Xcode
```

Para probar un cambio dentro de una app sin publicar, en su `settings.gradle`: `includeBuild("../nubit-mobile")`.

## Versiones

Semver. Un tag `vX.Y.Z` publica `io.nubit.mobile:{core,session,network}` en GitHub Packages. Para consumirlo, la app
necesita ese repositorio Maven y un token con `read:packages`.
