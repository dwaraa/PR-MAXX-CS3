package com.tamilmv

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.maxx.debrid.DebridManager
import com.maxx.debrid.DebridSettingsDialog

@CloudstreamPlugin
class TamilMVPlugin : Plugin() {
    override fun load(context: Context) {
        DebridManager.init(context)
        openSettings = { activityContext ->
            DebridSettingsDialog.show(activityContext)
        }
        registerMainAPI(TamilMVProvider())
    }
}
