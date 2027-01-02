package com.hinoesean.kusonime

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class KusonimePlugin : Plugin() {
    override fun load() {
        registerMainAPI(KusonimeProvider())
    }
}
