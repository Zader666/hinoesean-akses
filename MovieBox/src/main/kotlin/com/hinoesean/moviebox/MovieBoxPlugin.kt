package com.hinoesean.moviebox

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class MovieBoxPlugin : Plugin() {
    override fun load() {
        registerMainAPI(MovieBoxProvider())
    }
}
