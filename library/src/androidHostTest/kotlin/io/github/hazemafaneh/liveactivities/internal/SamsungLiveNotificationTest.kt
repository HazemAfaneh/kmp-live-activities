package io.github.hazemafaneh.liveactivities.internal

import android.app.Notification
import android.content.Context
import io.github.hazemafaneh.liveactivities.LiveActivityAndroidConfig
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
    fun samsungGetsNoGeminiFlagByDefault() {
        ShadowBuild.setManufacturer("samsung")
        assertFalse(
            buildNotification(LiveActivityAndroidConfig()).extras
                .containsKey(AndroidNotifications.SAMSUNG_AUTOMATION_EXTRA),
        )
    }

    @Test
    fun samsungGetsTheFlagWhenOptedIn() {
        ShadowBuild.setManufacturer("samsung")
        val extras = buildNotification(OPTED_IN).extras
        assertTrue(extras.getBoolean(AndroidNotifications.SAMSUNG_AUTOMATION_EXTRA))
        // Setting a style selects Samsung's private card format and undoes the opt-in.
        assertFalse(extras.containsKey("android.ongoingActivityNoti.style"))
    }

    @Test
    fun otherManufacturersGetNoSamsungExtra() {
        ShadowBuild.setManufacturer("Google")
        assertFalse(buildNotification(OPTED_IN).extras.containsKey(AndroidNotifications.SAMSUNG_AUTOMATION_EXTRA))
    }

    private fun buildNotification(androidConfig: LiveActivityAndroidConfig): Notification {
        val context: Context = RuntimeEnvironment.getApplication()
        return checkNotNull(
            AndroidNotifications.build(
                context = context,
                config = LiveActivityConfig(androidConfig = androidConfig),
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

    private companion object {
        val OPTED_IN = LiveActivityAndroidConfig(showAsGeminiAutomationOnSamsung = true)
    }
}
