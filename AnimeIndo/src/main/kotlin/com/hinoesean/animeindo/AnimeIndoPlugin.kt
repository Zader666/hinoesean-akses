package com.hinoesean.animeindo

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class AnimeIndoPlugin : Plugin() {
    override fun load() {
        registerMainAPI(AnimeIndoProvider())
    }
}
