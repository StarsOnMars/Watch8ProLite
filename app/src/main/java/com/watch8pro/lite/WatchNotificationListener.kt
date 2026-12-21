package com.watch8pro.lite

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

class WatchNotificationListener : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.packageName == packageName || sbn.isOngoing) return

        val extras = sbn.notification.extras
        val title = extras.getCharSequence("android.title")?.toString().orEmpty()
        val text = extras.getCharSequence("android.text")?.toString().orEmpty()
        if (title.isBlank() && text.isBlank()) return

        val packet = HryFineProtocol.buildNotification(appId = 0x01, title = title, text = text)
        WatchBleService.sendIfConnected(packet)
    }
}
