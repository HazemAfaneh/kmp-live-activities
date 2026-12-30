package io.github.hazemafaneh.liveactivities.internal

import android.app.Notification
import android.content.Context
import io.github.hazemafaneh.liveactivities.LiveActivityConfig
import io.github.hazemafaneh.liveactivities.LiveActivityNotificationContent
import io.github.hazemafaneh.liveactivities.ProgressStyleData
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBuild
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SamsungLiveNotificationTest {

    @Test
    fun samsungNotificationOptsIntoLiveUpdates() {
        ShadowBuild.setManufacturer("samsung")
        val extras = buildNotification().extras
        assertTrue(extras.getBoolean(AndroidNotifications.SAMSUNG_AUTOMATION_EXTRA))
        // Setting a style selects Samsung's private card format and undoes the opt-in.
        assertFalse(extras.containsKey("android.ongoingActivityNoti.style"))
    }

    @Test
    fun otherManufacturersGetNoSamsungExtra() {
        ShadowBuild.setManufacturer("Google")
        assertFalse(buildNotification().extras.containsKey(AndroidNotifications.SAMSUNG_AUTOMATION_EXTRA))
    }

    private fun buildNotification(): Notification {
        val context: Context = RuntimeEnvironment.getApplication()
        return checkNotNull(
            AndroidNotifications.build(
                context = context,
                config = LiveActivityConfig(),
                content = LiveActivityNotificationContent(
                    title = "Title",
                    text = "Text",
                    progressStyle = ProgressStyleData(progress = 50),
                ),
                activityId = "test",
                notificationId = 1,
            ),
        ).notification
    }
}
