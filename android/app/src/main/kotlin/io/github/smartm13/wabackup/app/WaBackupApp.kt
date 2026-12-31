package io.github.smartm13.wabackup.app

import android.app.Application
import io.github.smartm13.wabackup.app.di.AppGraph

class WaBackupApp : Application() {
    val graph: AppGraph by lazy { AppGraph(this) }
}
