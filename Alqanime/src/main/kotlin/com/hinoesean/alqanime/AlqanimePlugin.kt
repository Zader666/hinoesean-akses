package com.hinoesean.alqanime

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class AlqanimePlugin : Plugin() {
    override fun load() {
        registerMainAPI(AlqanimeProvider())
    }
}
