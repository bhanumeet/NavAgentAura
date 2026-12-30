package com.navagent.aura.rayneo

import android.app.Application
import com.ffalcon.mercury.android.sdk.MercurySDK

class NavAgentApp : Application() {
    override fun onCreate() {
        super.onCreate()
        MercurySDK.init(this)
    }
}
