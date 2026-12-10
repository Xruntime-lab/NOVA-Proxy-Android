package com.novaproxy.android

import android.app.Application
import com.novaproxy.android.service.ProxyController

class NovaProxyApp : Application() {
    override fun onCreate() {
        super.onCreate()
        ProxyController.init(this)
    }
}
