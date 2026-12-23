package io.nubit.mobile.network

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp

public actual fun platformHttpClient(): HttpClient = HttpClient(OkHttp)

internal actual val platformClientType: String = "android"
