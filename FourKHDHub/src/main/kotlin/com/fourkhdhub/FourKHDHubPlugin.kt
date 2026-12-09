package com.fourkhdhub

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.maxx.tmdb.OnDevicePosterServer

@CloudstreamPlugin
class FourKHDHubPlugin : Plugin() {
    override fun load(context: Context) {
        OnDevicePosterServer.init(context)
        registerMainAPI(FourKHDHubProvider())
    }
}
