package com.mohamedbadr.mbnetboost

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/** State shared between the VPN service and the screen. */
object VpnState {
    @Volatile
    var running: Boolean = false

    @Volatile
    var dnsIp: String = ""

    val forwarded = AtomicLong(0)

    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    fun notifyChanged() {
        for (listener in listeners) {
            try {
                listener()
            } catch (_: Exception) {
            }
        }
    }
}
