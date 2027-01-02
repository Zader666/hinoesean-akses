package com.hinoesean.drivenime

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class DrivenimePlugin : Plugin() {
    override fun load() {
        registerMainAPI(DrivenimeProvider())
    }
}
