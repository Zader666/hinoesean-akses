package com.hinoesean.ashame

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class AshamePlugin : Plugin() {
    override fun load() {
        registerMainAPI(AshameProvider())
    }
}
