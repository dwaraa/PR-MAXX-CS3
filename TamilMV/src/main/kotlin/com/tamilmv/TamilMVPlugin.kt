package com.tamilmv

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.maxx.debrid.DebridManager
import com.maxx.debrid.DebridSettingsDialog
import com.maxx.tmdb.OnDevicePosterServer

@CloudstreamPlugin
class TamilMVPlugin : Plugin() {
    override fun load(context: Context) {
        OnDevicePosterServer.init(context)
        DebridManager.init(context)
        openSettings = { activityContext ->
            DebridSettingsDialog.show(activityContext)
        }
        registerMainAPI(TamilMVProvider())
    }
}
