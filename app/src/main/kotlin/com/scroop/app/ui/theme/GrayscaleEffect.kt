package com.scroop.app.ui.theme

import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.os.Build
import android.view.View
import android.view.ViewTreeObserver
import android.view.inspector.WindowInspector
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalView

/**
 * Removes color saturation from everything the app draws, including images and emoji, while
 * [enabled]. Video in a SurfaceView is composited by the system and keeps its color.
 */
@Composable
fun GrayscaleEffect(enabled: Boolean) {
    val view = LocalView.current
    DisposableEffect(view, enabled) {
        val filter = if (enabled) GrayscaleWindows(view.rootView).also { it.apply() } else null
        onDispose { filter?.clear() }
    }
}

/**
 * Dialogs, menus, and bottom sheets are separate windows that a filter on the activity can't
 * reach. Opening one moves window focus, so each filtered window watches for that and picks up
 * any new ones. Listing windows needs Android 10; older versions filter the main window only.
 */
private class GrayscaleWindows(
    private val activityRoot: View
) : ViewTreeObserver.OnWindowFocusChangeListener, View.OnAttachStateChangeListener {

    private val paint = Paint().apply {
        colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) })
    }
    private val filtered = mutableSetOf<View>()

    fun apply() {
        val roots = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WindowInspector.getGlobalWindowViews()
        } else {
            listOf(activityRoot)
        }
        for (root in roots) {
            if (!filtered.add(root)) continue
            root.setLayerType(View.LAYER_TYPE_HARDWARE, paint)
            root.viewTreeObserver.addOnWindowFocusChangeListener(this)
            root.addOnAttachStateChangeListener(this)
        }
    }

    fun clear() {
        filtered.toList().forEach(::release)
    }

    private fun release(root: View) {
        filtered.remove(root)
        root.setLayerType(View.LAYER_TYPE_NONE, null)
        root.viewTreeObserver.removeOnWindowFocusChangeListener(this)
        root.removeOnAttachStateChangeListener(this)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) = apply()
    override fun onViewAttachedToWindow(v: View) = Unit
    override fun onViewDetachedFromWindow(v: View) = release(v)
}
