package org.fdroid.ui.panic

import android.app.Activity
import android.app.Application
import android.content.SharedPreferences
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.PackageManager.GET_SIGNATURES
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.application
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import info.guardianproject.panic.Panic
import info.guardianproject.panic.PanicResponder
import info.guardianproject.panic.PanicResponder.PREF_TRIGGER_PACKAGE_NAME
import info.guardianproject.panic.PanicResponder.getTriggerPackageName
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import mu.KotlinLogging
import org.fdroid.database.FDroidDatabase
import org.fdroid.index.IndexUtils.getPackageSigner
import org.fdroid.repo.RepoPreLoader
import org.fdroid.settings.OnboardingManager
import org.fdroid.settings.SettingsManager
import org.fdroid.ui.settings.AppIcon
import org.fdroid.ui.settings.AppIconManager
import org.fdroid.utils.IoDispatcher
import org.fdroid.utils.isInstalled

private const val PREF_PANIC_APP_SIGNER = "prefPanicAppSigner"

@HiltViewModel
class PanicSettingsViewModel
@Inject
constructor(
  app: Application,
  private val db: FDroidDatabase,
  private val repoPreLoader: RepoPreLoader,
  private val settingsManager: SettingsManager,
  private val appIconManager: AppIconManager,
  @param:IoDispatcher private val ioScope: CoroutineScope,
  onboardingManager: OnboardingManager,
) : AndroidViewModel(app) {

  private val log = KotlinLogging.logger {}

  val prefsFlow = settingsManager.prefsFlow
  val appFlow = prefsFlow.map { it.get<String>(PREF_TRIGGER_PACKAGE_NAME) }.distinctUntilChanged()
  val hideApp
    get() = settingsManager.prefs.getBoolean("pref_panic_hide", false)

  val resetRepos
    get() = settingsManager.prefs.getBoolean("pref_panic_reset_repos", false)

  val exitApp
    get() = settingsManager.prefs.getBoolean("pref_panic_exit", true)

  private val triggerSigners
    get() = settingsManager.prefs.getStringSet(PREF_PANIC_APP_SIGNER, null)

  private val pm = app.packageManager
  private val _state = MutableStateFlow(PanicSettingsState())
  val state = _state.asStateFlow()

  var showInstructionsState by mutableStateOf(false)

  var wasExitSet = exitApp

  var wasHideSet = hideApp

  init {
    // When the user enters panic settings, the onboarding was already seen.
    // We still call this here again to prevent a migration onboarding from showing up again
    // after setting up panic features for fresh installations. See #3399
    onboardingManager.onMainOnboardingSeen()
  }

  private val syncExitHidePrefs = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
    if (key == "pref_panic_exit") {
      val isExitSet = prefs.getBoolean("pref_panic_exit", true)
      // check whether exit preference was changed before attempting to sync
      if (isExitSet != wasExitSet) {
        wasExitSet = isExitSet
        val isHideSet = prefs.getBoolean("pref_panic_hide", false)
        // if exit is off, also set hide off
        if (!isExitSet && isHideSet) {
          prefsFlow.update { it.toMutablePreferences().apply { this["pref_panic_hide"] = false } }
        }
      }
    } else if (key == "pref_panic_hide") {
      val isHideSet = prefs.getBoolean("pref_panic_hide", false)
      // check whether hide preference was changed before attempting to sync
      if (isHideSet != wasHideSet) {
        wasHideSet = isHideSet
        val isExitSet = prefs.getBoolean("pref_panic_exit", true)
        if (isHideSet) {
          // if hide is on, trigger instructions dialog
          showInstructionsState = true
          // if hide is on, also set exit on
          if (!isExitSet) {
            prefsFlow.update { it.toMutablePreferences().apply { this["pref_panic_exit"] = true } }
          }
        }
      }
    }
  }

  init {
    settingsManager.prefs.registerOnSharedPreferenceChangeListener(syncExitHidePrefs)
    ioScope.launch {
      // set initial UI state
      val apps =
        listOf(null) +
          PanicResponder.resolveTriggerApps(pm).map { info -> info.activityInfo.toPanicApp() }
      val selected = getTriggerPackageName(application)
      _state.value =
        PanicSettingsState(
          panicApps = apps,
          selectedPanicApp =
            if (selected == null || selected == Panic.PACKAGE_NAME_NONE) {
              null
            } else {
              getPanicApp(selected)
            },
        )
      // migrate existing installations
      addSignersForExistingInstalls()
    }
    // react to panic app changes right away
    viewModelScope.launch {
      appFlow.drop(1).collect { packageName ->
        _state.update { it.copy(selectedPanicApp = getPanicApp(packageName)) }
      }
    }
  }

  override fun onCleared() {
    // remove listener to avoid leaks
    settingsManager.prefs.unregisterOnSharedPreferenceChangeListener(syncExitHidePrefs)
  }

  fun changeAppIcon(appIcon: AppIcon) {
    appIconManager.setAppIcon(appIcon)
  }

  fun resetDb() {
    val job = ioScope.launch {
      db.getRepositoryDao().clearAll()
      repoPreLoader.addPreloadedRepositories(db)
    }
    // hard wait for data to be cleared
    runBlocking { job.join() }
  }

  private fun getPanicApp(packageName: String?): PanicApp? {
    if (packageName == null) return null
    return try {
      pm.getPackageInfo(packageName, 0)?.applicationInfo?.toPanicApp()
    } catch (e: Exception) {
      log.error(e) { "Failed to get package info for $packageName" }
      null
    }
  }

  private fun ApplicationInfo.toPanicApp() =
    PanicApp(packageName = packageName, name = loadLabel(pm).toString())

  private fun ActivityInfo.toPanicApp() =
    PanicApp(packageName = packageName, name = loadLabel(pm).toString())

  // provide a way to set this preference directly when receiving intent from panic app
  fun setTriggerPackageName(triggerPackageName: String?) {
    // update the flow so the drop-down shows the correct value selected
    prefsFlow.update {
      it.toMutablePreferences().apply { this[PREF_TRIGGER_PACKAGE_NAME] = triggerPackageName }
    }

    // additionally update the state so that the drop-down preview shows the correct value
    _state.update { it.copy(selectedPanicApp = getPanicApp(triggerPackageName)) }
  }

  fun pinTriggerSigners(packageName: String?) {
    ioScope.launch {
      val signers = getSigners(packageName)
      log.info { "Pinning certs for $packageName: $signers" }
      settingsManager.prefs.edit { putStringSet(PREF_PANIC_APP_SIGNER, signers) }
    }
  }

  /**
   * Returns true if the pinned trigger signers intersect with the signers of the given package
   * name. This is used to determine if a panic trigger is allowed from a given package.
   */
  fun isAllowedTrigger(packageName: String?): Boolean {
    // we may not have had a chance to pin signers for existing installs: race condition
    addSignersForExistingInstalls()

    // now we can check allowed signers
    if (packageName == null) return false
    val pinnedSigners = triggerSigners ?: return false
    val signers = getSigners(packageName)
    return pinnedSigners.intersect(signers ?: emptySet()).isNotEmpty()
  }

  @Suppress("DEPRECATION")
  private fun getSigners(packageName: String?): Set<String>? {
    if (packageName == null) return null
    val packageInfo =
      try {
        pm.getPackageInfo(packageName, GET_SIGNATURES)
      } catch (e: PackageManager.NameNotFoundException) {
        log.warn(e) { "Failed to get package info for $packageName" }
        return null
      }
    return packageInfo.signatures?.map { getPackageSigner(it.toByteArray()) }?.toSet()
  }

  private fun addSignersForExistingInstalls() {
    // set pinned signer for existing installations - can be removed after some time has passed
    val triggerPackageName = getTriggerPackageName(application)
    if (triggerSigners == null && !triggerPackageName.isNullOrEmpty()) {
      if (isInstalled(application, triggerPackageName)) {
        log.info { "Adding signers for existing panic trigger package $triggerPackageName" }
        pinTriggerSigners(triggerPackageName)
      } else {
        log.warn { "Panic trigger package $triggerPackageName is not installed" }
      }
    }
  }
}

fun getCallerPackageName(activity: Activity): String? {
  // attempt various methods of determining the package that started this activity
  if (activity.callingPackage != null) {
    return activity.callingPackage
  }
  if (activity.callingActivity?.packageName != null) {
    return activity.callingActivity?.packageName
  }
  return null
}
