package com.nous.wxhook.sync

import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/** 全 App 共享 OkHttpClient：复用连接池/线程池，避免每个客户端实例各建一套。 */
internal object SharedHttp {
    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
}
