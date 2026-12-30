package com.etesync.syncadapter.utils

import android.app.Activity
import android.view.View
import com.etesync.syncadapter.R
import com.getkeepsafe.taptargetview.TapTarget
import com.getkeepsafe.taptargetview.TapTargetView

object ShowcaseBuilder {
    fun show(activity: Activity, target: View, description: String) {
        TapTargetView.showFor(activity,
                TapTarget.forView(target, activity.getString(R.string.tourguide_title), description)
                        .outerCircleColor(R.color.secondaryDarkColor)
                        .textColor(android.R.color.white)
                        .transparentTarget(true)
                        .cancelable(true))
    }
}
