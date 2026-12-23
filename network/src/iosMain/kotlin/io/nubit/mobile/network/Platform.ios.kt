package io.nubit.mobile.network

import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin

public actual fun platformHttpClient(): HttpClient = HttpClient(Darwin)

internal actual val platformClientType: String = "ios"
