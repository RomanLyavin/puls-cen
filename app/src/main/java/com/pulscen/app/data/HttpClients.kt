package com.pulscen.app.data

import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * Общие HTTP-клиенты приложения: один пул соединений на всё приложение.
 */
object HttpClients {
    /** Запросы к магазинам (страницы и открытые API). */
    val browsers: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    /** Запросы к Supabase и GitHub. */
    val api: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(45, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }
}
