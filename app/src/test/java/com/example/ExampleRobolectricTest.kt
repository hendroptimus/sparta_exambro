package com.example

import android.content.Context
import android.view.View
import android.view.WindowManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

    @Test
    fun `read string from context`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val appName = context.getString(R.string.app_name)
        assertTrue("Expected non-blank app_name", appName.isNotBlank())
    }

    @Test
    fun `initial setup screen is visible without FLAG_SECURE`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java)
            .create()
            .start()
            .resume()
            .get()

        val setupOverlay = activity.findViewById<View>(R.id.setupOverlay)
        assertEquals(View.VISIBLE, setupOverlay.visibility)

        val isSecure = (activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0
        assertFalse("FLAG_SECURE should be off on initial setup screen", isSecure)
    }

    @Test
    fun `persisted violation lock survives restart and enforces FLAG_SECURE`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = ExamPreferences(context)
        prefs.setBaseUrl("http://192.168.1.10/sparta-browser/")
        prefs.setViolationCount(1)
        prefs.setViolationLocked(true, byServer = true)

        val activity = Robolectric.buildActivity(MainActivity::class.java)
            .create()
            .start()
            .resume()
            .get()

        val lockOverlay = activity.findViewById<View>(R.id.violationLockOverlay)
        assertEquals(View.VISIBLE, lockOverlay.visibility)

        val isSecure = (activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0
        assertTrue("FLAG_SECURE must be active while session is violation-locked", isSecure)
    }

    @Test
    fun `exam preferences validates urls pin and max violations`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = ExamPreferences(context)
        assertEquals(1, prefs.getMaxViolations())
        prefs.setMaxViolations(3)
        assertEquals(3, prefs.getMaxViolations())
        prefs.clearViolationState()
        assertEquals(0, prefs.getViolationCount())
        assertFalse(prefs.isViolationLocked())

        assertTrue(prefs.verifyAdminPin("3333"))
        assertFalse(prefs.verifyAdminPin("0000"))
        assertTrue(ExamPreferences.isValidHttpUrl("http://192.168.1.10/sparta-browser/"))
        assertTrue(ExamPreferences.isValidHttpUrl("https://ujian.smkn3tjp.sch.id"))
        assertFalse(ExamPreferences.isValidHttpUrl("http://[IP_SERVER]/sparta-browser/"))
        assertFalse(ExamPreferences.isValidHttpUrl("javascript:alert(1)"))
    }

    @Test
    fun `exam api client parses lock unlock and exit json flexibly`() {
        val api = ExamApiClient()

        val serverLocked = api.parseExamStatusJson("""{"status":"locked","violation_count":2}""")!!
        assertTrue(serverLocked.isLocked)
        assertTrue(serverLocked.hasExplicitLockState)
        assertEquals(2, serverLocked.violationCount)

        val serverFlagLocked = api.parseExamStatusJson("""{"data":{"locked":1,"violations":"3"}}""")!!
        assertTrue(serverFlagLocked.isLocked)
        assertTrue(serverFlagLocked.hasExplicitLockState)
        assertEquals(3, serverFlagLocked.violationCount)

        val serverUnlocked = api.parseExamStatusJson("""{"status":"active","locked":false}""")!!
        assertFalse(serverUnlocked.isLocked)
        assertTrue(serverUnlocked.hasExplicitLockState)

        val exited = api.parseExamStatusJson("""{"exit_unlocked":true,"status":"exited"}""")!!
        assertTrue(exited.exitUnlocked)
        assertEquals("exited", exited.status)

        val empty = api.parseExamStatusJson("""{}""")!!
        assertFalse(empty.isLocked)
        assertFalse(empty.hasExplicitLockState)
    }
}
