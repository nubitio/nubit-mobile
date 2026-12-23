package io.nubit.mobile.network

import io.ktor.client.HttpClient

/** A client on the platform's engine: OkHttp on Android, NSURLSession on iOS. */
public expect fun platformHttpClient(): HttpClient

/** `X-Client-Type`: it makes the backend answer with tokens in the body instead of cookies. */
internal expect val platformClientType: String
