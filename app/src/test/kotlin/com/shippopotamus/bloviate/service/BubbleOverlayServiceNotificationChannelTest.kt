package com.shippopotamus.bloviate.service

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import androidx.core.app.NotificationCompat
import com.shippopotamus.bloviate.R
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowNotificationManager
import tech.apter.junit.jupiter.robolectric.RobolectricExtension

/**
 * BLO-213: notification channel setup for [BubbleOverlayService] is
 * create-only at [NotificationManager.IMPORTANCE_LOW] with no badge and
 * never deletes the existing channel across restarts.
 */
@ExtendWith(RobolectricExtension::class)
@Config(sdk = [34], shadows = [RecordingShadowNotificationManager::class])
class BubbleOverlayServiceNotificationChannelTest {
    private lateinit var context: Application
    private lateinit var notificationManager: NotificationManager
    private lateinit var shadowManager: RecordingShadowNotificationManager
    private lateinit var service: BubbleOverlayService

    @BeforeEach
    fun setup() {
        context = RuntimeEnvironment.getApplication()
        notificationManager = context.getSystemService(NotificationManager::class.java)
        shadowManager = Shadow.extract(notificationManager)
        shadowManager.deleteAttempts.clear()
        service = Robolectric.buildService(BubbleOverlayService::class.java).get()
    }

    @Test
    fun `repeated channel creation is idempotent at IMPORTANCE_LOW without deleting`() {
        repeat(3) {
            service.createNotificationChannel()
        }

        val channels = notificationManager.notificationChannels
        assertEquals(1, channels.size)
        val channel = channels.single()
        assertEquals(BubbleOverlayService.CHANNEL_ID, channel.id)
        assertEquals(NotificationManager.IMPORTANCE_LOW, channel.importance)
        assertFalse(channel.canShowBadge())
        assertEquals(context.getString(R.string.bubble_channel_name), channel.name.toString())
        assertTrue(shadowManager.deleteAttempts.isEmpty())
    }

    @Test
    fun `existing IMPORTANCE_LOW channel is preserved across restarts without deleting`() {
        val existing =
            NotificationChannel(
                BubbleOverlayService.CHANNEL_ID,
                context.getString(R.string.bubble_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                setShowBadge(false)
            }
        notificationManager.createNotificationChannel(existing)

        repeat(2) {
            service.createNotificationChannel()
        }

        val channels = notificationManager.notificationChannels
        assertEquals(1, channels.size)
        assertEquals(NotificationManager.IMPORTANCE_LOW, channels.single().importance)
        assertTrue(shadowManager.deleteAttempts.isEmpty())
    }

    @Test
    fun `existing higher-importance channel converges to IMPORTANCE_LOW without deleting`() {
        val existing =
            NotificationChannel(
                BubbleOverlayService.CHANNEL_ID,
                context.getString(R.string.bubble_channel_name),
                NotificationManager.IMPORTANCE_DEFAULT,
            )
        notificationManager.createNotificationChannel(existing)

        repeat(2) {
            service.createNotificationChannel()
        }

        val channels = notificationManager.notificationChannels
        assertEquals(1, channels.size)
        assertEquals(NotificationManager.IMPORTANCE_LOW, channels.single().importance)
        assertTrue(shadowManager.deleteAttempts.isEmpty())
    }

    @Test
    fun `foreground notification is ongoing, silent, and hides timestamp`() {
        val notification = service.buildNotification()

        assertEquals(BubbleOverlayService.CHANNEL_ID, notification.channelId)
        assertTrue(NotificationCompat.getOngoing(notification))
        assertFalse(NotificationCompat.getShowWhen(notification))
        assertEquals(NotificationCompat.GROUP_KEY_SILENT, notification.group)
        assertEquals(
            NotificationCompat.GROUP_ALERT_SUMMARY,
            NotificationCompat.getGroupAlertBehavior(notification),
        )
    }
}

/**
 * Records [NotificationManager.deleteNotificationChannel] invocations
 * because [ShadowNotificationManager.createNotificationChannel] clears a
 * previously deleted ID from its deleted-channel map when recreated.
 */
@Implements(NotificationManager::class)
class RecordingShadowNotificationManager : ShadowNotificationManager() {
    val deleteAttempts: MutableList<String> = mutableListOf()

    @Implementation
    override fun deleteNotificationChannel(channelId: String) {
        deleteAttempts += channelId
        super.deleteNotificationChannel(channelId)
    }
}
