package com.tcoaal.rusfi

import android.app.Application
import com.google.android.material.color.DynamicColors

class RusfiApp : Application() {
    override fun onCreate() {
        super.onCreate()
        DynamicColors.applyToActivitiesIfAvailable(this)
    }
}
