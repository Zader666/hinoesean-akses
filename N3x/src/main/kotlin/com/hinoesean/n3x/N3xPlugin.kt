package com.hinoesean.n3x

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class N3xPlugin : Plugin() {
    override fun load() {
        registerMainAPI(N3xProvider())
    }
}
