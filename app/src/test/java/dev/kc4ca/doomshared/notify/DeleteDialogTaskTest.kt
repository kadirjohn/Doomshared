package dev.kc4ca.doomshared.notify

import android.app.Application
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import dev.kc4ca.doomshared.settings.SettingsActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DeleteDialogTaskTest {

    @Test
    fun `overlay consent launch uses an isolated task that can receive results`() {
        val app = RuntimeEnvironment.getApplication()
        val sender = PendingIntent.getActivity(
            app, 0, Intent(app, SettingsActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        ).intentSender
        ResultNotifier.launchDeleteDialog(app, "session", sender)

        val launch = shadowOf(app).nextStartedActivity
        val consent = ComponentName(app, DeleteDialogTrampolineActivity::class.java)
        assertEquals(consent, launch.component)
        val expectedFlags = Intent.FLAG_ACTIVITY_NEW_TASK or
            Intent.FLAG_ACTIVITY_MULTIPLE_TASK or
            Intent.FLAG_ACTIVITY_NO_ANIMATION
        assertEquals(expectedFlags, launch.flags and expectedFlags)

        @Suppress("DEPRECATION") // Robolectric shadows the int-flags overload.
        val info = app.packageManager.getActivityInfo(consent, 0)
        assertTrue(info.taskAffinity.isNullOrEmpty())
        assertEquals(0, info.flags and ActivityInfo.FLAG_NO_HISTORY)
        assertEquals(ActivityInfo.FLAG_EXCLUDE_FROM_RECENTS, info.flags and ActivityInfo.FLAG_EXCLUDE_FROM_RECENTS)
    }
}
