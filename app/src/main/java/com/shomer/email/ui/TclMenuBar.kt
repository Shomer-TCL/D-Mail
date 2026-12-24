package com.shomer.email.ui

import android.app.Activity
import android.app.Application
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import java.util.Collections
import java.util.WeakHashMap

/**
 * Keeps the TCL flip phone's "MenuBar" out of every window of this app.
 *
 * On this ROM every Activity.setContentView() adds TCL's own soft-key strip, an
 * android.widget.MenuBar (id 0x01020062, full width x 30 px, at the bottom), as the last,
 * top-most child of the DecorView. Its labels are filled only by apps that use TCL's private
 * MenuBar API, so for us it is a dead strip over the bottom of the screen. The app is built for
 * this phone only, so this is always on:
 *  1. request TCL's window feature 15 (FEATURE_NO_MENUBAR) before the content is set;
 *  2. call Activity.removeMenuBar() after it;
 *  3. a layout-time guard sets any MenuBar that shows up again to GONE.
 * [install] does this for every activity. On any other phone each step is a harmless no-op:
 * an unused feature bit, a missing method, and no matching view.
 */
object TclMenuBar {
    /** TCL addition to Window: FEATURE_MENUBAR = 14, FEATURE_NO_MENUBAR = 15. */
    const val FEATURE_NO_MENUBAR = 15

    /** com.android.internal.R.id.decor_menu_bar. */
    const val MENUBAR_ID = 0x01020062

    private const val MENUBAR_CLASS = "android.widget.MenuBar"

    private val guarded: MutableSet<Activity> =
        Collections.newSetFromMap(WeakHashMap<Activity, Boolean>())

    /** Call once from Application.onCreate. */
    @JvmStatic
    fun install(app: Application) {
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            // API 29+: before the activity's own onCreate, so before setContentView.
            override fun onActivityPreCreated(activity: Activity, savedInstanceState: Bundle?) {
                beforeContent(activity)
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                // Older versions: from inside super.onCreate, still before the content.
                if (Build.VERSION.SDK_INT < 29) beforeContent(activity)
            }

            override fun onActivityPostCreated(activity: Activity, savedInstanceState: Bundle?) {
                afterContent(activity)
            }

            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityResumed(activity: Activity) {
                afterContent(activity)
            }

            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {
                guarded.remove(activity)
            }
        })
    }

    /** Call before the content is set. Throws nothing, also when the content is already set. */
    @JvmStatic
    fun beforeContent(activity: Activity) {
        try {
            activity.requestWindowFeature(FEATURE_NO_MENUBAR)
        } catch (_: Throwable) {
        }
    }

    /** Call after the content is set; safe to call again (one layout guard per activity). */
    @JvmStatic
    fun afterContent(activity: Activity) {
        try {
            Activity::class.java.getMethod("removeMenuBar").invoke(activity)
        } catch (_: Throwable) {
        }
        hide(activity)
        val decor = activity.window?.peekDecorView() ?: return
        if (!guarded.add(activity)) return
        try {
            decor.viewTreeObserver.addOnGlobalLayoutListener(
                ViewTreeObserver.OnGlobalLayoutListener { hide(activity) }
            )
        } catch (_: Throwable) {
            guarded.remove(activity)
        }
    }

    /** Hides every TCL MenuBar in the window. Returns how many were visible. */
    @JvmStatic
    fun hide(activity: Activity): Int {
        val decor = activity.window?.peekDecorView() ?: return 0
        return hideIn(decor)
    }

    private fun hideIn(v: View): Int {
        if (isMenuBar(v)) {
            if (v.visibility == View.GONE) return 0
            v.visibility = View.GONE
            return 1
        }
        var n = 0
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) n += hideIn(v.getChildAt(i))
        }
        return n
    }

    @JvmStatic
    fun isMenuBar(v: View): Boolean {
        var c: Class<*>? = v.javaClass
        while (c != null) {
            if (c.name == MENUBAR_CLASS) return true
            c = c.superclass
        }
        return v.id == MENUBAR_ID && v.javaClass.name.contains("MenuBar")
    }
}
