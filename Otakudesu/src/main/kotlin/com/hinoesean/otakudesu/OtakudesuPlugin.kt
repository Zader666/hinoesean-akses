package com.hinoesean.otakudesu

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class OtakudesuPlugin : Plugin() {
    override fun load() {
        registerMainAPI(OtakudesuProvider())
        registerExtractorAPI(DesuMoedesu())
        registerExtractorAPI(DesuBetaPlayer())
        registerExtractorAPI(DesuHdPlayer())
        registerExtractorAPI(DesustreamInfoPlayer())
        registerExtractorAPI(UpdesuPlayer())
        registerExtractorAPI(OdvidhidePlayer())
    }
}
