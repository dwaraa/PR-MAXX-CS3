package com.einthusan

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.maxx.tmdb.OnDevicePosterServer

@CloudstreamPlugin
class EinthusanPlugin : Plugin() {
    override fun load(context: Context) {
        OnDevicePosterServer.init(context)
        // Register the Einthusan MainAPI provider into Cloudstream
        registerMainAPI(EinthusanProvider())
    }
}
