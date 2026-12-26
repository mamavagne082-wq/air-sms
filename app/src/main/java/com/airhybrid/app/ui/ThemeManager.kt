package com.airhybrid.app.ui

import android.app.Activity
import com.airhybrid.app.R
import com.airhybrid.app.core.AppTheme

object ThemeManager {
    fun applyTheme(activity: Activity, theme: AppTheme) {
        val styleRes = when (theme) {
            AppTheme.MIDNIGHT -> R.style.Theme_AirHybrid_Midnight
            AppTheme.OBSIDIAN -> R.style.Theme_AirHybrid_Obsidian
            AppTheme.ARCTIC -> R.style.Theme_AirHybrid_Arctic
            AppTheme.OCEAN -> R.style.Theme_AirHybrid_Ocean
        }
        activity.setTheme(styleRes)
    }

    fun routeColorRes(route: com.airhybrid.app.core.RouteMode): Int = when (route) {
        com.airhybrid.app.core.RouteMode.ONLINE -> R.color.status_online
        com.airhybrid.app.core.RouteMode.LAN -> R.color.status_lan
        com.airhybrid.app.core.RouteMode.MESH -> R.color.status_mesh
    }
}
