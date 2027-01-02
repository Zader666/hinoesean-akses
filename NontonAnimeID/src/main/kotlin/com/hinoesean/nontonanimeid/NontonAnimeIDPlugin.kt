package com.hinoesean.nontonanimeid

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class NontonAnimeIDPlugin : Plugin() {
    override fun load() {
        registerMainAPI(NontonAnimeIDProvider())
    }
}
