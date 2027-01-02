package com.hinoesean.anisail

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class AnisailPlugin : Plugin() {
    override fun load() {
        registerMainAPI(AnisailProvider())
    }
}
