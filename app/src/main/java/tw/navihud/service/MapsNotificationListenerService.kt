package tw.navihud.service

import android.app.Notification
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.Icon
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import tw.navihud.data.repository.HudStateRepository

/**
 * 核心架構 3 - 來源 A（導航指引）：
 * 監聽 `com.google.android.apps.maps` 的常駐導航通知，
 * 解析轉向圖示 `Bitmap`、距離、路名與提示文字，並交由 `NavigationInstructionParser` 進行高德式視覺強化解析。
 */
class MapsNotificationListenerService : NotificationListenerService() {

    companion object {
        const val GOOGLE_MAPS_PACKAGE = "com.google.android.apps.maps"

        @Volatile
        var isConnected: Boolean = false
            private set
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        isConnected = true
        // 連線時立即掃描目前活動中的 Google Maps 導航通知
        runCatching {
            activeNotifications?.forEach { sbn ->
                if (sbn.packageName == GOOGLE_MAPS_PACKAGE) {
                    processMapsNotification(sbn)
                }
            }
        }
    }

    override fun onListenerDisconnected() {
        isConnected = false
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        if (sbn.packageName == GOOGLE_MAPS_PACKAGE) {
            processMapsNotification(sbn)
        }
    }

    private fun processMapsNotification(sbn: StatusBarNotification) {
        val notification = sbn.notification ?: return
        val extras = notification.extras ?: return

        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim().orEmpty()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim().orEmpty()

        val effectiveText = if (bigText.isNotEmpty() && bigText.length > text.length) bigText else text
        if (title.isEmpty() && effectiveText.isEmpty()) return

        // 嘗試擷取通知內的轉向大圖示 (Large Icon)
        val iconBitmap = extractLargeIconBitmap(notification)

        HudStateRepository.onNavigationNotificationReceived(
            title = title,
            text = effectiveText,
            subText = subText,
            iconBitmap = iconBitmap
        )
    }

    private fun extractLargeIconBitmap(notification: Notification): Bitmap? {
        return runCatching {
            val largeIcon: Icon? = notification.getLargeIcon()
            if (largeIcon != null) {
                val drawable = largeIcon.loadDrawable(this)
                if (drawable != null) {
                    return@runCatching drawableToBitmap(drawable)
                }
            }
            @Suppress("DEPRECATION")
            val legacyBitmap = notification.extras?.getParcelable<Bitmap>(Notification.EXTRA_LARGE_ICON)
            legacyBitmap
        }.getOrNull()
    }

    private fun drawableToBitmap(drawable: Drawable): Bitmap {
        if (drawable is BitmapDrawable && drawable.bitmap != null) {
            return drawable.bitmap
        }
        val width = drawable.intrinsicWidth.coerceAtLeast(64)
        val height = drawable.intrinsicHeight.coerceAtLeast(64)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, canvas.width, canvas.height)
        drawable.draw(canvas)
        return bitmap
    }
}
