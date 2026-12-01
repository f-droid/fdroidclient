package org.fdroid.ui.details

import android.content.Intent
import android.content.Intent.ACTION_DELETE
import android.content.Intent.EXTRA_RETURN_RESULT
import android.content.pm.ApplicationInfo.FLAG_SYSTEM
import android.net.Uri
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.core.content.pm.PackageInfoCompat.getLongVersionCode
import androidx.core.net.toUri
import androidx.core.os.LocaleListCompat
import androidx.lifecycle.asFlow
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import org.fdroid.LocaleChooser.getBestLocale
import org.fdroid.UpdateChecker
import org.fdroid.database.AppPrefs
import org.fdroid.database.AppVersion
import org.fdroid.database.FDroidDatabase
import org.fdroid.database.Repository
import org.fdroid.download.NetworkState
import org.fdroid.index.RepoManager
import org.fdroid.install.ApkFileProvider
import org.fdroid.install.AppInstallManager
import org.fdroid.install.InstallState
import org.fdroid.repo.RepoPreLoader
import org.fdroid.settings.SettingsManager
import org.fdroid.ui.apps.AppWithIssueItem
import org.fdroid.utils.Loaded
import org.fdroid.utils.Loading
import org.fdroid.utils.sha256

private const val TAG = "DetailsPresenter"

@Composable
fun DetailsPresenter(
  db: FDroidDatabase,
  dispatcher: CoroutineDispatcher,
  repoManager: RepoManager,
  repoPreLoader: RepoPreLoader,
  updateChecker: UpdateChecker,
  settingsManager: SettingsManager,
  appInstallManager: AppInstallManager,
  permissionManager: PermissionManager,
  viewModel: AppDetailsViewModel,
  packageInfoFlow: StateFlow<AppInfo?>,
  currentRepoIdFlow: StateFlow<Long?>,
  showAntiFeaturesOnboardingFlow: StateFlow<Boolean>,
  appsWithIssuesFlow: StateFlow<List<AppWithIssueItem>?>,
  networkStateFlow: StateFlow<NetworkState>,
): AppDetailsItem? {
  val packagePair = packageInfoFlow.collectAsState().value ?: return null
  val packageName = packagePair.packageName
  val packageInfo = packagePair.packageInfo
  val currentRepoId = currentRepoIdFlow.collectAsState().value
  val appsWithIssues = appsWithIssuesFlow.collectAsState().value
  val appDao = db.getAppDao()
  val loadableApp =
    produceState(Loading(), currentRepoId) {
        withContext(dispatcher) {
          if (currentRepoId == null) {
            val flow = appDao.getApp(packageName).asFlow()
            flow.collect { value = Loaded(it) }
          } else {
            value = Loaded(appDao.getApp(currentRepoId, packageName))
          }
        }
      }
      .value
  val app =
    when (loadableApp) {
      is Loading -> return null
      is Loaded if loadableApp.value != null -> loadableApp.value
      else -> return NotFoundAppDetailsItem
    }
  val versions =
    produceState<List<AppVersion>?>(null, currentRepoId) {
        withContext(dispatcher) {
          if (currentRepoId == null) {
            db.getVersionDao().getAppVersions(app.repoId, packageName).asFlow().collect {
              value = it
            }
          } else {
            db.getVersionDao().getAppVersions(currentRepoId, packageName).asFlow().collect {
              value = it
            }
          }
        }
      }
      .value
  val appPrefs =
    produceState<AppPrefs?>(null, packageName) {
        withContext(dispatcher) {
          db.getAppPrefsDao().getAppPrefs(packageName).asFlow().collect { value = it }
        }
      }
      .value
  val preferredRepoId =
    remember(packageName, appPrefs) {
      appPrefs?.preferredRepoId ?: app.repoId // DB loads preferred repo first, so we remember it
    }
  val installedSigner =
    remember(packageInfo?.packageName) {
      @Suppress("DEPRECATION") // so far we had issues with the new way of getting sigs
      packageInfo?.signatures?.get(0)?.let { sha256(it.toByteArray()) }
    }
  val installedVersionCode = packageInfo?.let { getLongVersionCode(packageInfo) }
  val suggestedVersion =
    remember(versions, appPrefs, installedSigner) {
      if (versions == null || appPrefs == null) {
        null
      } else {
        updateChecker.getSuggestedVersion(
          versions = versions,
          preferredSigner = installedSigner ?: app.metadata.preferredSigner,
          releaseChannels = appPrefs.releaseChannels,
          preferencesGetter = {
            // the suggested version shouldn't be affected by ignored versions
            appPrefs.copy(ignoreVersionCodeUpdate = 0)
          },
        )
      }
    }
  val loadableRepo =
    produceState(Loading(), app) {
        withContext(dispatcher) { value = Loaded(repoManager.getRepository(app.repoId)) }
      }
      .value
  val repo =
    when (loadableRepo) {
      is Loading -> return null
      is Loaded -> loadableRepo.value ?: return NotFoundAppDetailsItem
    }
  val repositories =
    produceState(emptyList(), packageName) {
        withContext(dispatcher) {
          val repos =
            appDao.getRepositoryIdsForApp(packageName).mapNotNull { repoId ->
              repoManager.getRepository(repoId)
            }
          // show repo chooser only if
          // * app is in more than one repo, or
          // * app is from a non-default repo
          value =
            if (repos.size > 1) repos
            else if (repo.address in repoPreLoader.defaultRepoAddresses) emptyList() else repos
        }
      }
      .value
  val installFlow = remember(packageName) { appInstallManager.getAppFlow(packageName) }
  val installState = installFlow.collectAsState(InstallState.Unknown).value

  val possibleUpdate =
    remember(versions, appPrefs, packageInfo) {
      if (versions == null || appPrefs == null || packageInfo == null) {
        null
      } else {
        updateChecker.getUpdate(
          versions = versions,
          packageInfo = packageInfo,
          releaseChannels = appPrefs.releaseChannels,
          // ignoring existing preferences to include ignored versions
          preferencesGetter = null,
        )
      }
    }
  val installedVersion = packageInfo?.let {
    val installedVersions = versions?.filter { it.versionCode == installedVersionCode }
    when (installedVersions?.size) {
      null -> null
      0 -> null
      1 -> installedVersions.first()
      // more than version with the same version code, find a matching signer
      else ->
        installedVersions.find {
          val versionSigners = it.signer?.sha256?.toSet()
          // F-Droid allows versions without a signer entry, allow those
          if (versionSigners != null && installedSigner != null) {
            versionSigners.intersect(setOf(installedSigner)).isNotEmpty()
          } else {
            true
          }
        }
    }
  }
  // produce permissions off UiThread
  val permissionMap =
    produceState<Map<String, List<Permission>>?>(null, versions) {
        withContext(dispatcher) {
          val perms = versions?.associate { version ->
            Pair(version.file.sha256, permissionManager.getPermissions(version))
          }
          value = perms
        }
      }
      .value
  val authorName = app.authorName
  val authorHasMoreThanOneApp =
    authorName != null &&
      produceState(false) {
          withContext(dispatcher) {
            db.getAppDao().hasAuthorMoreThanOneApp(authorName).asFlow().collect { value = it }
          }
        }
        .value
  val issue =
    remember(appsWithIssues) { appsWithIssues?.find { it.packageName == packageName }?.issue }
  val locales = LocaleListCompat.getDefault()
  val name = app.metadata.name.getBestLocale(locales)
  Log.d(TAG, "Presenting app details:")
  Log.d(TAG, "   app '$name' ($packageName) in ${repo.address}")
  Log.d(TAG, "   versions: ${versions?.size}")
  Log.d(TAG, "   appPrefs: $appPrefs")
  Log.d(TAG, "   installState: $installState")
  return LoadedAppDetailsItem(
    repository = repo,
    preferredRepoId = preferredRepoId,
    repositories = repositories,
    dbApp = app,
    actions =
      AppDetailsActions(
        installAction = viewModel::install,
        requestUserConfirmation = viewModel::requestUserConfirmation,
        checkUserConfirmation = viewModel::checkUserConfirmation,
        cancelInstall = viewModel::cancelInstall,
        onUninstallResult = viewModel::onUninstallResult,
        onRepoChanged = viewModel::onRepoChanged,
        onPreferredRepoChanged = viewModel::onPreferredRepoChanged,
        onNotWarnWhenMetered = viewModel::onNotWarnWhenMetered,
        allowBetaVersions = viewModel::allowBetaUpdates,
        onAntiFeaturesOnboardingSeen = viewModel::onAntiFeaturesOnboardingSeen,
        ignoreAllUpdates =
          if (installedVersionCode == null && (appPrefs == null || !appPrefs.ignoreAllUpdates)) {
            null
          } else {
            viewModel::ignoreAllUpdates
          },
        ignoreThisUpdate =
          if (
            installedVersionCode == null ||
              possibleUpdate == null ||
              possibleUpdate.versionCode <= installedVersionCode
          ) {
            null
          } else {
            viewModel::ignoreThisUpdate
          },
        shareApk =
          if (installedVersionCode == null) {
            null
          } else {
            ApkFileProvider.getIntent(packageName)
          },
        uninstallIntent = // don't offer to uninstall system apps
        if (
            packageInfo != null && ((packageInfo.applicationInfo?.flags ?: 0) and FLAG_SYSTEM) == 0
          ) {
            Intent(ACTION_DELETE).apply {
              setData(Uri.fromParts("package", packageInfo.packageName, null))
              putExtra(EXTRA_RETURN_RESULT, true)
            }
          } else {
            null
          },
        launchIntent = packagePair.launchIntent,
        shareIntent = getShareIntent(repo, packageName, name ?: ""),
      ),
    installState = installState,
    networkState = networkStateFlow.collectAsState().value,
    versions =
      versions?.map { version ->
        val signerCompatible =
          installedSigner == null || version.signer?.sha256?.first() == installedSigner
        VersionItem(
          version = version,
          isInstalled = installedVersion == version,
          isSuggested = suggestedVersion == version,
          isCompatible = version.isCompatible,
          isSignerCompatible = signerCompatible,
          showInstallButton =
            if (!signerCompatible || installState.showProgress) {
              false
            } else {
              (installedVersionCode ?: 0) < version.versionCode
            },
          permissions = permissionMap?.get(version.file.sha256) ?: emptyList(),
        )
      },
    installedVersion = installedVersion,
    installedVersionCode = installedVersionCode,
    installedVersionName = packageInfo?.versionName,
    installedSigner = installedSigner,
    suggestedVersion = suggestedVersion,
    possibleUpdate = possibleUpdate,
    appPrefs = appPrefs,
    showAntiFeaturesOnboarding = showAntiFeaturesOnboardingFlow.collectAsState().value,
    issue = issue,
    authorHasMoreThanOneApp = authorHasMoreThanOneApp,
    localeList = locales,
    proxy = settingsManager.proxyConfig,
  )
}

private fun getShareIntent(repo: Repository, packageName: String, appName: String): Intent? {
  val webBaseUrl = repo.webBaseUrl ?: return null
  val shareUri = webBaseUrl.toUri().buildUpon().appendPath(packageName).build()
  val uriIntent =
    Intent(Intent.ACTION_SEND).apply {
      setType("text/plain")
      putExtra(Intent.EXTRA_SUBJECT, appName)
      putExtra(Intent.EXTRA_TITLE, appName)
      putExtra(Intent.EXTRA_TEXT, shareUri.toString())
    }
  return Intent.createChooser(uriIntent, appName)
}
