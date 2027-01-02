package com.hinoesean.movieboxku

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class MovieBoxKuPlugin : Plugin() {
    override fun load() {
        registerMainAPI(MovieBoxKuProvider())
    }
}
