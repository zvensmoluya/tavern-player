package io.github.zvensmoluya.tavernplayer.app

import android.Manifest
import android.app.Application
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.zvensmoluya.tavernplayer.R
import io.github.zvensmoluya.tavernplayer.conversation.ReplyResult
import io.github.zvensmoluya.tavernplayer.conversation.ReplyTracker
import java.io.IOException
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** No message, model, character or provider data crosses this boundary. */
class ReplyNotifications(private val app: Application) : AndroidViewModel(app) {
    private val manager = app.getSystemService(NotificationManager::class.java)
    val tracker = ReplyTracker(::publish)
    var visible = false
    var enabled by mutableStateOf(false)
        private set
    var pendingId by mutableStateOf<String?>(null)
        private set

    init {
        viewModelScope.launch {
            app.playerUiDataStore.data.map { it[ENABLED] == true }
                .catch { if (it !is IOException) throw it }
                .collect { enabled = it }
        }
    }

    fun enable(value: Boolean) {
        if (!value) {
            enabled = false
            manager.activeNotifications.filter { it.notification.channelId == CHANNEL }
                .forEach { manager.cancel(it.tag, it.id) }
        }
        viewModelScope.launch {
            try { app.playerUiDataStore.edit { it[ENABLED] = value } }
            catch (_: IOException) { enabled = false }
        }
    }

    fun receive(intent: Intent) {
        if (intent.component?.className != ENTRY || intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        pendingId = intent.data?.lastPathSegment
    }

    fun consumed() { pendingId = null }

    fun allowed() = manager.areNotificationsEnabled() &&
        manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE

    private fun publish(id: String, outcome: ReplyResult) {
        if (!enabled || (visible && app.getSystemService(PowerManager::class.java).isInteractive &&
                !app.getSystemService(KeyguardManager::class.java).isKeyguardLocked)) return
        if (Build.VERSION.SDK_INT >= 33 &&
            app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        try {
            if (!allowed()) return
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "后台回复", NotificationManager.IMPORTANCE_DEFAULT))
            val intent = Intent().setClassName(app, ENTRY)
                .setData(Uri.Builder().scheme("reply").authority("conversation").appendPath(id).build())
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            val open = PendingIntent.getActivity(app, 0, intent, PendingIntent.FLAG_IMMUTABLE)
            val text = when (outcome) {
                ReplyResult.COMPLETE -> "新的回复已生成，点击查看"
                ReplyResult.PARTIAL -> "本次回复未完整生成，点击查看"
                ReplyResult.FAILED -> "本次生成失败，点击查看详情"
            }
            val notification = Notification.Builder(app, CHANNEL)
                .setSmallIcon(R.drawable.ic_reply_notification)
                .setContentTitle(app.getString(R.string.app_name))
                .setContentText(text)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
            manager.notify(id, NOTIFICATION, notification)
        } catch (_: SecurityException) {
            // Permission may be revoked between the check and posting.
        }
    }

    private companion object {
        const val ENTRY = "io.github.zvensmoluya.tavernplayer.app.OpenReply"
        const val CHANNEL = "replies"
        const val NOTIFICATION = 1
        val ENABLED = booleanPreferencesKey("background_reply_notifications")
    }
}
