package com.andblink.displayoffset

import android.app.Application
import com.andblink.displayoffset.shizuku.ShizukuSessionManager
import com.andblink.displayoffset.state.OffsetStore

class AndBlinkApplication : Application() {

    lateinit var offsetStore: OffsetStore
        private set

    lateinit var shizukuManager: ShizukuSessionManager
        private set

    override fun onCreate() {
        super.onCreate()
        offsetStore = OffsetStore(this)
        shizukuManager = ShizukuSessionManager(this).apply { register() }
    }

    override fun onTerminate() {
        shizukuManager.unbindUserService()
        shizukuManager.unregister()
        super.onTerminate()
    }
}

