package android.app

import android.content.Context

object ActivityThread {
    @Volatile var application: Context? = null
    @JvmStatic fun currentApplication(): Context? = application
}
