package com.scrcpy.remote.session

import com.scrcpy.remote.data.MirrorSettings
import com.scrcpy.remote.scrcpy.AppPackage
import com.scrcpy.remote.scrcpy.CaptureOrientation

/**
 * The settings a one-app window needs, applied without touching the saved profile.
 *
 * A virtual display starts empty, so the app has to be named for the session as well: the server
 * opens it on the display this session captures. The screen that asked for this mode is a view
 * onto one app, not onto the device, so everything that would darken or rotate the device screen
 * is cleared here.
 */
internal object SingleAppLaunch {

    fun usable(packageName: String?): Boolean =
        !packageName.isNullOrBlank() && AppPackage.isSendable(packageName)

    fun settings(base: MirrorSettings, packageName: String): MirrorSettings = base.copy(
        virtualDisplay = "",
        displayId = 0,
        camera = null,
        startApp = packageName,
        captureOrientation = CaptureOrientation.FOLLOW_DEVICE,
        turnScreenOff = false,
        powerOffOnClose = false,
    )
}
