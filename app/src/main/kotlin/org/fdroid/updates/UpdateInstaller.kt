package org.fdroid.updates

import android.content.Context
import androidx.core.os.LocaleListCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.min
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import mu.KotlinLogging
import org.fdroid.LocaleChooser.getBestLocale
import org.fdroid.database.AppMetadata
import org.fdroid.database.AppVersion
import org.fdroid.database.FDroidDatabase
import org.fdroid.index.RepoManager
import org.fdroid.install.AppInstallManager
import org.fdroid.install.InstallState
import org.fdroid.ui.apps.AppUpdateItem
import org.fdroid.ui.utils.isAppInForeground
import org.fdroid.utils.IoDispatcher

/**
 * Encapsulates installation orchestration for app updates.
 *
 * Responsibilities:
 * * decide pre-approval behavior for batch updates
 * * update other apps in parallel with bounded concurrency
 * * defer updating the client app itself until the end
 */
@Singleton
class UpdateInstaller
@Inject
constructor(
  @param:ApplicationContext private val context: Context,
  private val db: FDroidDatabase,
  private val repoManager: RepoManager,
  private val appInstallManager: AppInstallManager,
  @param:IoDispatcher private val coroutineScope: CoroutineScope,
) {
  private val log = KotlinLogging.logger {}

  companion object {
    private const val UNKNOWN_APP_NAME = "Unknown"
    private const val MAX_CONCURRENT_UPDATES = 8
  }

  /**
   * Applies all provided updates.
   *
   * @param appsToUpdate the update items to install
   * @param canAskPreApprovalNow whether pre-approval may be requested now
   */
  suspend fun updateAll(appsToUpdate: List<AppUpdateItem>, canAskPreApprovalNow: Boolean) {
    if (appsToUpdate.isEmpty()) return
    val canRequestPreApproval = canAskPreApprovalNow && appsToUpdate.size == 1
    val isForeground = context.isAppInForeground()

    val queue = setWaitingGetQueue(appsToUpdate)

    try {
      // Update all non-self apps first, then our own package at the end.
      updateAppsInParallel(queue.updates, canRequestPreApproval)

      // If available, we update ourselves last
      queue.ownAppUpdate?.let { update ->
        if (isForeground) {
          // enable the receiver only if the app was in the foreground when updates were started,
          // so the user can easily re-launch it. It will get disabled again in the app's onCreate
          SelfUpdateReceiver.enable(context)
        }
        updateApp(update, canRequestPreApproval)
      }
    } finally {
      // If the coroutine was canceled or an exception occurred before install() was called,
      // ensure the Waiting state is cleared so the apps don't get stuck.
      // cancel() is a no-op if own app completed installed and is no longer in Waiting.
      queue.updates.forEach { appInstallManager.cancel(it.item.packageName) }
      queue.ownAppUpdate?.let { appInstallManager.cancel(it.item.packageName) }
    }
  }

  private fun setWaitingGetQueue(appsToUpdate: List<AppUpdateItem>): UpdateQueue {
    // set all apps to "waiting for install" state, so the UI can reflect that immediately
    val queue = appsToUpdate.map { update ->
      val app = db.getAppDao().getApp(update.repoId, update.packageName)
      WaitingUpdate(
        item = update,
        metadata = app?.metadata,
      )
    }
    val waitingStates = queue.associate { update ->
      update.item.packageName to
        InstallState.Waiting(
          name =
            update.metadata?.name?.getBestLocale(LocaleListCompat.getDefault()) ?: UNKNOWN_APP_NAME,
          versionName = update.item.update.versionName,
          currentVersionName = update.item.installedVersionName,
          lastUpdated = update.item.update.added,
        )
    }
    // some apps may already be updating,
    // so we only set the waiting state for those that are not already in progress
    // and only trigger a new updater run for those
    val acceptedPackageNames = appInstallManager.setWaitingStates(waitingStates)

    // separate the update for our own app (if present) from the rest,
    // so we can defer it until the end and do all other updates in parallel first
    val (ownAppList, otherApps) =
      queue
        .filter { it.item.packageName in acceptedPackageNames }
        .partition { it.item.packageName == context.packageName }

    return UpdateQueue(
      ownAppUpdate = ownAppList.firstOrNull(),
      updates = otherApps,
    )
  }

  private suspend fun updateAppsInParallel(
    apps: List<WaitingUpdate>,
    canRequestPreApproval: Boolean,
  ) {
    val concurrencyLimit = min(Runtime.getRuntime().availableProcessors(), MAX_CONCURRENT_UPDATES)
    val semaphore = Semaphore(concurrencyLimit)
    var num = 0
    log.info { "Updating ${apps.size} apps with concurrency limit $concurrencyLimit" }
    apps
      .map { update ->
        coroutineScope.launch {
          // acquire a permit for the update, so we don't run too many in parallel
          // FIXME a job is considered completed when we need to ask for user approval,
          //  so as the user approves updates one by one, more updates will start,
          //  which may lead to too many concurrent updates.
          //  In practice, no adverse effects were observed even with ~50 updates,
          //  so maybe not high priority.
          semaphore.withPermit {
            num += 1
            log.info { "Starting update for ${update.item.packageName} (${num}/${apps.size})" }
            currentCoroutineContext().ensureActive()
            updateApp(update, canRequestPreApproval)
          }
        }
      }
      .joinAll()

    currentCoroutineContext().ensureActive()
  }

  private suspend fun updateApp(update: WaitingUpdate, canAskPreApprovalNow: Boolean) {
    appInstallManager.install(
      packageName = update.item.packageName,
      appMetadata = update.metadata,
      version = update.item.update as AppVersion,
      currentVersionName = update.item.installedVersionName,
      repo = repoManager.getRepository(update.item.repoId),
      iconModel = update.item.iconModel,
      canAskPreApprovalNow = canAskPreApprovalNow,
    )
  }
}

private data class UpdateQueue(
  val ownAppUpdate: WaitingUpdate?,
  val updates: List<WaitingUpdate>,
)

private data class WaitingUpdate(
  val item: AppUpdateItem,
  val metadata: AppMetadata?,
)
