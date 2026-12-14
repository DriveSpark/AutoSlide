package com.ttxz.autoslide

import android.app.Application
import com.ttxz.autoslide.core.Prefs

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        instance = this
        // 修复历史版本把 macro_last_loop(Int) 混进 macro_ 前缀导致的崩溃数据
        runCatching { Prefs.dropLegacyMacroEntries(this) }
        // 老版本「固定时间」默认会导致无广告也乱滑，一次性切到「广告后」
        runCatching { Prefs.migrateToAdEndOnce(this) }
    }

    companion object {
        lateinit var instance: App
            private set
    }
}
