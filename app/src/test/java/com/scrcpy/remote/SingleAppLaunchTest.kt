package com.scrcpy.remote

import com.scrcpy.remote.data.MirrorSettings
import com.scrcpy.remote.data.VirtualDisplaySpec
import com.scrcpy.remote.scrcpy.CaptureOrientation
import com.scrcpy.remote.session.DesktopViewport
import com.scrcpy.remote.session.SingleAppLaunch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The one-app window is a session override; the saved profile must survive it untouched. */
class SingleAppLaunchTest {
    @Test fun asksForAVirtualDisplayAndNamesTheAppToOpenThere() {
        val settings = SingleAppLaunch.settings(
            MirrorSettings(virtualDisplay = null, displayId = 2, turnScreenOff = true,
                powerOffOnClose = true, captureOrientation = CaptureOrientation.LOCK_CURRENT),
            "com.example.notes",
        )
        assertEquals("", settings.virtualDisplay)
        assertEquals(0, settings.displayId)
        assertEquals("com.example.notes", settings.startApp)
        assertEquals(CaptureOrientation.FOLLOW_DEVICE, settings.captureOrientation)
        assertFalse(settings.turnScreenOff)
        assertFalse(settings.powerOffOnClose)
        assertNull(settings.camera)
    }

    @Test fun aViewerSizedDisplayIsAcceptedWithLiveResizing() {
        // The session replaces the empty spec with the viewer's screen before starting the
        // server. Nothing in this combination may trip ScrcpyOptions' requirement that a
        // resizable display has video, control, a display and no camera.
        val viewer = DesktopViewport(1080, 2340, 480).display(1600)
        assertNull(VirtualDisplaySpec.error(viewer.spec))
        val settings = SingleAppLaunch.settings(MirrorSettings(), "com.example.notes")
            .copy(virtualDisplay = viewer.spec)
        val options = settings.toOptions().copy(flexDisplay = true)
        assertEquals(viewer.spec, options.newDisplay)
        assertTrue(options.video)
        assertTrue(options.control)
        assertNull(options.camera)
    }

    @Test fun theOriginalProfileIsNotChanged() {
        val original = MirrorSettings(startApp = null, turnScreenOff = true)
        SingleAppLaunch.settings(original, "com.example.notes")
        assertEquals(null, original.startApp)
        assertTrue(original.turnScreenOff)
    }

    @Test fun onlyARealPackageNameCanBeSentAsAnAppToOpen() {
        assertTrue(SingleAppLaunch.usable("com.example.notes"))
        assertFalse(SingleAppLaunch.usable(null))
        assertFalse(SingleAppLaunch.usable(""))
        assertFalse(SingleAppLaunch.usable("com.example;reboot"))
    }
}
