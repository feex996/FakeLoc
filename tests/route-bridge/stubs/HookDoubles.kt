package io.github.cobylinweiqi.fakeloc.xposed

import java.util.concurrent.CopyOnWriteArrayList

object HookState {
    @Volatile var testPackageName = "example.target"
    fun packageName(): String = testPackageName
}

object HookKit {
    data class Entry(val level: String, val tag: String, val text: String, val thread: String)
    val entries = CopyOnWriteArrayList<Entry>()
    private fun log(level: String, tag: String, message: String, error: Throwable?) {
        entries += Entry(level, tag, message + (error?.let { ": $it" } ?: ""), Thread.currentThread().name)
    }
    fun info(tag: String, message: String) = log("INFO", tag, message, null)
    fun warn(tag: String, message: String, error: Throwable? = null) = log("WARN", tag, message, error)
    fun error(tag: String, message: String, error: Throwable? = null) = log("ERROR", tag, message, error)
}
