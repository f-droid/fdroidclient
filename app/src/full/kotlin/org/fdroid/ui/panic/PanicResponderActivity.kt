package org.fdroid.ui.panic

import android.content.Intent
import android.os.Bundle
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import dagger.hilt.android.AndroidEntryPoint
import info.guardianproject.panic.Panic
import info.guardianproject.panic.PanicResponder
import info.guardianproject.panic.PanicResponder.receivedTriggerFromConnectedApp
import mu.KotlinLogging
import org.fdroid.ui.settings.AppIcon

/**
 * This [AppCompatActivity] is purely to run events in response to a panic trigger. It needs to be
 * an `AppCompatActivity` rather than a [android.app.Service] so that it can fetch some of the
 * required information about what sent the [Intent]. This is therefore an `AppCompatActivity`
 * without any UI, which is a special case in Android. All the code must be in [onCreate] and
 * [finish] must be called at the end of that method.
 *
 * @see PanicResponder.receivedTriggerFromConnectedApp
 */
@AndroidEntryPoint
class PanicResponderActivity : AppCompatActivity() {

  private val log = KotlinLogging.logger {}
  private val viewModel: PanicSettingsViewModel by viewModels()

  public override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)

    val intent = getIntent()
    if (!Panic.isTriggerIntent(intent)) {
      finish()
      return
    }

    // received intent from panic app
    log.info { "Received Panic Trigger..." }

    if (receivedTriggerFromConnectedApp(this)) {
      val callerPackageName = getCallerPackageName(this)
      val isAllowedTrigger = viewModel.isAllowedTrigger(callerPackageName)
      if (isAllowedTrigger) {
        if (viewModel.hideApp) {
          viewModel.changeAppIcon(AppIcon.Calculator)
        }
        if (viewModel.resetRepos) {
          viewModel.resetDb()
        }
      } else {
        // unset panic app as current one has same package name, but different signature
        log.error { "Panic trigger from package with unexpected signature: $callerPackageName" }
        viewModel.setTriggerPackageName(null)
      }
    }

    // exit and clear, if not deactivated
    if (viewModel.exitApp) {
      ExitActivity.exitAndRemoveFromRecentApps(this)
      finishAndRemoveTask()
    } else {
      finish()
    }
  }
}
