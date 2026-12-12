package com.singtun.android

import android.app.Application
import com.singtun.android.data.AdblockRuleSetManager
import com.singtun.android.data.ProfileRepository
import com.singtun.android.vpn.SingTunStateStore
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.SetupOptions

class SingTunApp : Application() {

    lateinit var profileRepository: ProfileRepository
        private set

    lateinit var adblockRuleSetManager: AdblockRuleSetManager
        private set

    override fun onCreate() {
        super.onCreate()
        profileRepository = ProfileRepository(filesDir)
        adblockRuleSetManager = AdblockRuleSetManager(filesDir)
        SingTunStateStore.init(this)

        val options = SetupOptions().apply {
            basePath = filesDir.absolutePath
            workingPath = filesDir.absolutePath
            tempPath = cacheDir.absolutePath
            fixAndroidStack = true
            commandServerListenPort = 0
            logMaxLines = 250L
            crashReportSource = "SingTun"
            appVersion = BuildConfig.VERSION_NAME
            appMarketingVersion = BuildConfig.VERSION_NAME
            oomKillerEnabled = false
            powerReportEnabled = false
        }
        runCatching { Libbox.setup(options) }
    }
}
