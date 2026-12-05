package com.scrcpy.remote

import com.scrcpy.remote.session.RemoteAppPicker
import org.junit.Assert.assertEquals
import org.junit.Test

/** Parsing the ADB-only package list: errors share the stream with the answer. */
class RemoteAppPickerTest {
    @Test fun onlyPackageLinesBecomeApps() {
        val output = """
            package:com.example.notes
            package:org.mozilla.firefox
            Error: package manager is busy
            package:com.example.notes
              package:com.example.camera
            package:com.example;reboot
            package:1com.example
        """.trimIndent()
        assertEquals(
            listOf("com.example.camera", "com.example.notes", "org.mozilla.firefox"),
            RemoteAppPicker.parse(output),
        )
    }

    @Test fun anEmptyOrFailedAnswerIsAnEmptyList() {
        assertEquals(emptyList<String>(), RemoteAppPicker.parse(""))
        assertEquals(emptyList<String>(), RemoteAppPicker.parse("Error: device offline"))
    }
}
