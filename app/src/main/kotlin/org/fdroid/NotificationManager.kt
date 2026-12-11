package org.fdroid

import android.Manifest.permission.POST_NOTIFICATIONS
import android.app.PendingIntent
import android.app.PendingIntent.FLAG_IMMUTABLE
import android.app.PendingIntent.FLAG_UPDATE_CURRENT
import android.content.Context
import android.content.Intent
import android.content.Intent.ACTION_MAIN
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.net.Uri
import android.os.Build.VERSION.SDK_INT
import android.provider.Settings
import androidx.annotation.StringRes
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationCompat.BigTextStyle
import androidx.core.app.NotificationCompat.CATEGORY_REMINDER
import androidx.core.app.NotificationCompat.CATEGORY_SERVICE
import androidx.core.app.NotificationCompat.PRIORITY_HIGH
import androidx.core.app.NotificationCompat.PRIORITY_MAX
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.NotificationManagerCompat.IMPORTANCE_DEFAULT
import androidx.core.app.NotificationManagerCompat.IMPORTANCE_LOW
import androidx.core.app.NotificationManagerCompat.IMPORTANCE_MAX
import androidx.core.content.ContextCompat.checkSelfPermission
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import mu.KotlinLogging
import org.fdroid.install.InstallNotificationState
import org.fdroid.ui.navigation.IntentRouter.Companion.ACTION_MY_APPS
import org.fdroid.updates.UpdateNotificationState

@Singleton
class NotificationManager
@Inject
constructor(@param:ApplicationContext private val context: Context) {

  private val log = KotlinLogging.logger {}
  private val nm = NotificationManagerCompat.from(context)
  private var lastRepoUpdateNotification = 0L

  companion object {
    const val NOTIFICATION_ID_REPO_UPDATE: Int = 1
    const val NOTIFICATION_ID_APP_INSTALLS: Int = 2
    const val NOTIFICATION_ID_APP_INSTALL_SUCCESS: Int = 3
    const val NOTIFICATION_ID_APP_UPDATES_AVAILABLE: Int = 4
    const val NOTIFICATION_ID_SELF_UPDATE: Int = 5
    const val NOTIFICATION_ID_PRIVILEGED_EXTENSION_MIGRATION: Int = 6
    private const val CHANNEL_UPDATES = "update-channel"
    private const val CHANNEL_INSTALLS = "install-channel"
    private const val CHANNEL_INSTALL_SUCCESS = "install-success-channel"
    private const val CHANNEL_UPDATES_AVAILABLE = "updates-available-channel"
    private const val CHANNEL_SELF_UPDATE = "self-update-channel"
    private const val CHANNEL_PRIVILEGED_EXTENSION_MIGRATION = "privileged-extension-channel"
  }

  init {
    createNotificationChannels()
  }

  private fun createNotificationChannels() {
    val channels =
      listOf(
        NotificationChannelCompat.Builder(CHANNEL_UPDATES, IMPORTANCE_LOW)
          .setName(s(R.string.notification_channel_updates_title))
          .setDescription(s(R.string.notification_channel_updates_description))
          .build(),
        NotificationChannelCompat.Builder(CHANNEL_INSTALLS, IMPORTANCE_LOW)
          .setName(s(R.string.notification_channel_installs_title))
          .setDescription(s(R.string.notification_channel_installs_description))
          .build(),
        NotificationChannelCompat.Builder(CHANNEL_INSTALL_SUCCESS, IMPORTANCE_LOW)
          .setName(s(R.string.notification_channel_install_success_title))
          .setDescription(s(R.string.notification_channel_install_success_description))
          .build(),
        NotificationChannelCompat.Builder(CHANNEL_UPDATES_AVAILABLE, IMPORTANCE_DEFAULT)
          .setName(s(R.string.notification_channel_updates_available_title))
          .setDescription(s(R.string.notification_channel_updates_available_description))
          .build(),
        NotificationChannelCompat.Builder(CHANNEL_SELF_UPDATE, IMPORTANCE_MAX)
          .setName(s(R.string.notification_channel_self_update_title))
          .setDescription(s(R.string.notification_channel_self_update_description))
          .build(),
        NotificationChannelCompat.Builder(CHANNEL_PRIVILEGED_EXTENSION_MIGRATION, IMPORTANCE_MAX)
          .setName(s(R.string.notification_channel_privileged_extension_migration_title))
          .setDescription(
            s(R.string.notification_channel_privileged_extension_migration_description),
          )
          .build(),
      )
    nm.createNotificationChannelsCompat(channels)
  }

  fun showUpdateRepoNotification(msg: String, throttle: Boolean = true, progress: Int? = null) {
    if (!throttle || System.currentTimeMillis() - lastRepoUpdateNotification > 500) {
      val n = getRepoUpdateNotification(msg, progress).build()
      lastRepoUpdateNotification = System.currentTimeMillis()
      if (checkSelfPermission(context, POST_NOTIFICATIONS) == PERMISSION_GRANTED) {
        nm.notify(NOTIFICATION_ID_REPO_UPDATE, n)
      }
    }
  }

  fun cancelUpdateRepoNotification() {
    nm.cancel(NOTIFICATION_ID_REPO_UPDATE)
  }

  fun getRepoUpdateNotification(msg: String? = null, progress: Int? = null) =
    NotificationCompat.Builder(context, CHANNEL_UPDATES)
      .setSmallIcon(R.drawable.ic_refresh)
      .setCategory(CATEGORY_SERVICE)
      .setContentTitle(context.getString(R.string.banner_updating_repositories))
      .setContentText(msg)
      .setContentIntent(getMainActivityPendingIntent(context))
      .setOngoing(true)
      .setProgress(100, progress ?: 0, progress == null)

  fun showAppUpdatesAvailableNotification(notificationState: UpdateNotificationState) {
    val n = getAppUpdatesAvailableNotification(notificationState).build()
    if (checkSelfPermission(context, POST_NOTIFICATIONS) == PERMISSION_GRANTED) {
      nm.notify(NOTIFICATION_ID_APP_UPDATES_AVAILABLE, n)
    }
  }

  private fun getAppUpdatesAvailableNotification(
    state: UpdateNotificationState,
  ): NotificationCompat.Builder {
    val pi = getMyAppsPendingIntent(context)
    return NotificationCompat.Builder(context, CHANNEL_UPDATES_AVAILABLE)
      .setSmallIcon(R.drawable.ic_notification)
      .setPriority(PRIORITY_HIGH)
      .setContentTitle(state.getTitle(context))
      .setContentIntent(pi)
      .setStyle(BigTextStyle().bigText(state.getBigText()))
      .setOngoing(false)
      .setAutoCancel(true)
  }

  val isAppUpdatesAvailableNotificationShowing: Boolean
    get() =
      nm.activeNotifications.any { notification ->
        notification.id == NOTIFICATION_ID_APP_UPDATES_AVAILABLE
      }

  fun cancelAppUpdatesAvailableNotification() {
    log.info { "cancel app updates available notification" }
    nm.cancel(NOTIFICATION_ID_APP_UPDATES_AVAILABLE)
  }

  fun showAppInstallNotification(installNotificationState: InstallNotificationState) {
    // TODO we may need some throttling when many apps download at the same time
    val n = getAppInstallNotification(installNotificationState).build()
    if (checkSelfPermission(context, POST_NOTIFICATIONS) == PERMISSION_GRANTED) {
      log.debug { "Show app install notification" }
      nm.notify(NOTIFICATION_ID_APP_INSTALLS, n)
    }
  }

  fun getAppInstallNotification(state: InstallNotificationState): NotificationCompat.Builder {
    val pi = getMyAppsPendingIntent(context)
    val builder =
      NotificationCompat.Builder(context, CHANNEL_INSTALLS)
        .setSmallIcon(R.drawable.ic_notification)
        .setCategory(CATEGORY_SERVICE)
        .setContentTitle(state.getTitle(context))
        .setContentIntent(pi)
        .setOngoing(state.isInstallingSomeApp)
        .apply {
          // Android 7.1.1 seems to have a bug with empty bigText, so we only set it if non-empty
          val bigText = state.getBigText(context)
          if (bigText.isNotEmpty()) {
            setStyle(BigTextStyle().bigText(bigText))
          }
          if (state.isInstallingSomeApp) {
            setProgress(100, state.percent ?: 0, state.percent == null)
          }
        }
    return builder
  }

  fun cancelAppInstallNotification() {
    log.debug { "Cancel app install notification" }
    nm.cancel(NOTIFICATION_ID_APP_INSTALLS)
  }

  fun showInstallSuccessNotification(installNotificationState: InstallNotificationState) {
    val n = getInstallSuccessNotification(installNotificationState).build()
    if (checkSelfPermission(context, POST_NOTIFICATIONS) == PERMISSION_GRANTED) {
      nm.notify(NOTIFICATION_ID_APP_INSTALL_SUCCESS, n)
    }
  }

  fun getInstallSuccessNotification(state: InstallNotificationState): NotificationCompat.Builder {
    val pi = getMyAppsPendingIntent(context)
    val builder =
      NotificationCompat.Builder(context, CHANNEL_INSTALL_SUCCESS)
        .setSmallIcon(R.drawable.ic_notification)
        .setCategory(CATEGORY_SERVICE)
        .setContentTitle(state.getSuccessTitle(context))
        .setStyle(BigTextStyle().bigText(state.getSuccessBigText()))
        .setContentIntent(pi)
        .setAutoCancel(true)
    return builder
  }

  fun showSelfUpdateNotification() {
    val pi = getMyAppsPendingIntent(context)
    val app = context.getString(R.string.app_name)
    val title = context.getString(R.string.notification_self_update_title, app)
    val builder =
      NotificationCompat.Builder(context, CHANNEL_SELF_UPDATE)
        .setSmallIcon(R.drawable.ic_notification)
        .setCategory(CATEGORY_REMINDER)
        .setContentTitle(title)
        .setPriority(PRIORITY_MAX)
        .setContentIntent(pi)
        .setAutoCancel(true)
    val n = builder.build()
    if (checkSelfPermission(context, POST_NOTIFICATIONS) == PERMISSION_GRANTED) {
      nm.notify(NOTIFICATION_ID_SELF_UPDATE, n)
    }
  }

  fun cancelSelfUpdateNotification() {
    nm.cancel(NOTIFICATION_ID_SELF_UPDATE)
  }

  fun showPrivilegedExtensionMigrationNotification() {
    val pi = getManageUnknownAppSourcesPendingIntent(context)
    val app = context.getString(R.string.app_name)
    val title =
      if (SDK_INT < 26)
        context.getString(R.string.notification_privileged_extension_migration_title_sdk25)
      else context.getString(R.string.notification_privileged_extension_migration_title)
    val text = context.getString(R.string.notification_privileged_extension_migration_text, app)
    val builder =
      NotificationCompat.Builder(context, CHANNEL_PRIVILEGED_EXTENSION_MIGRATION)
        .setSmallIcon(R.drawable.ic_notification)
        .setCategory(CATEGORY_REMINDER)
        .setContentTitle(title)
        .setContentText(text)
        .setPriority(PRIORITY_MAX)
        .setContentIntent(pi)
        .setAutoCancel(false)
    val n = builder.build()
    if (checkSelfPermission(context, POST_NOTIFICATIONS) == PERMISSION_GRANTED) {
      nm.notify(NOTIFICATION_ID_PRIVILEGED_EXTENSION_MIGRATION, n)
    }
  }

  fun cancelPrivilegedExtensionMigrationNotification() {
    nm.cancel(NOTIFICATION_ID_PRIVILEGED_EXTENSION_MIGRATION)
  }

  private fun getMainActivityPendingIntent(context: Context): PendingIntent {
    val i = Intent(ACTION_MAIN).apply { setClass(context, MainActivity::class.java) }
    val flags = FLAG_UPDATE_CURRENT or FLAG_IMMUTABLE
    return PendingIntent.getActivity(context, 0, i, flags)
  }

  private fun getMyAppsPendingIntent(context: Context): PendingIntent {
    val i = Intent(ACTION_MY_APPS).apply { setClass(context, MainActivity::class.java) }
    val flags = FLAG_UPDATE_CURRENT or FLAG_IMMUTABLE
    return PendingIntent.getActivity(context, 0, i, flags)
  }

  private fun getManageUnknownAppSourcesPendingIntent(context: Context): PendingIntent {
    val i =
      if (SDK_INT < 26) Intent(Settings.ACTION_SECURITY_SETTINGS)
      else
        Intent(
          Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
          Uri.parse("package:${context.packageName}"),
        )
    val flags = FLAG_UPDATE_CURRENT or FLAG_IMMUTABLE
    return PendingIntent.getActivity(context, 0, i, flags)
  }

  private fun s(@StringRes id: Int): String {
    return context.getString(id)
  }
}
