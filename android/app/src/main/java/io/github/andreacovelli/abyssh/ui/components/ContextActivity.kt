package io.github.andreacovelli.abyssh.ui.components

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper

/** Unwraps nested [ContextWrapper]s to find the hosting [Activity] of type [T]. */
internal inline fun <reified T : Activity> Context.findActivity(): T? {
    var current: Context? = this
    while (current is ContextWrapper) {
        if (current is T) return current
        current = current.baseContext
    }
    return null
}
