package com.hinoesean.lendrive

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class LendrivePlugin : Plugin() {
    override fun load() {
        registerMainAPI(LendriveProvider())
    }
}
