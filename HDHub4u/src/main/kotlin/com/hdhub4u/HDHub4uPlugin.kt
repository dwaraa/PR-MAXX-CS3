package com.hdhub4u

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.maxx.tmdb.OnDevicePosterServer

@CloudstreamPlugin
class HDHub4uPlugin : Plugin() {
    override fun load(context: Context) {
        OnDevicePosterServer.init(context)
        registerMainAPI(HDHub4uProvider())
    }
}
