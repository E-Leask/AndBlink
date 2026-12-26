package com.andblink.displayoffset

import android.app.Application
import com.andblink.displayoffset.imu.ImuPoseManager
import com.andblink.displayoffset.shizuku.ShizukuSessionManager
import com.andblink.displayoffset.state.OffsetStore

class AndBlinkApplication : Application() {

    lateinit var offsetStore: OffsetStore
        private set

    lateinit var shizukuManager: ShizukuSessionManager
        private set

    lateinit var imuPoseManager: ImuPoseManager
        private set

    override fun onCreate() {
        super.onCreate()
        offsetStore = OffsetStore(this)
        shizukuManager = ShizukuSessionManager(this).apply { register() }
        imuPoseManager = ImuPoseManager(this, offsetStore).apply { register() }
    }

    override fun onTerminate() {
        imuPoseManager.unregister()
        shizukuManager.unbindUserService()
        shizukuManager.unregister()
        super.onTerminate()
    }
}
