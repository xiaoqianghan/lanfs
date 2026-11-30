package com.lanfs.app

import android.os.Handler
import android.os.Looper

/** Process-wide server status shared by the service and the activity. Updates arrive on the main thread. */
object ServerState {
    sealed class Status {
        object Stopped : Status()
        data class Running(val urls: List<String>, val rootLabel: String) : Status()
        data class Failed(val message: String) : Status()
    }

    @Volatile var status: Status = Status.Stopped
        private set

    private val listeners = mutableListOf<(Status) -> Unit>()
    private val main = Handler(Looper.getMainLooper())

    fun set(s: Status) {
        status = s
        main.post { listeners.toList().forEach { it(s) } }
    }

    fun observe(l: (Status) -> Unit) { listeners.add(l); l(status) }
    fun remove(l: (Status) -> Unit) { listeners.remove(l) }
}
