package org.fdroid.ui

import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.compose.material3.adaptive.ExperimentalMaterial3AdaptiveApi
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.material3.adaptive.layout.calculatePaneScaffoldDirective
import androidx.compose.material3.adaptive.navigation3.ListDetailSceneStrategy
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import org.fdroid.search.SavedSearch
import org.fdroid.ui.apps.myAppsEntry
import org.fdroid.ui.categories.CategoryItem
import org.fdroid.ui.details.NoAppSelected
import org.fdroid.ui.details.appDetailsEntry
import org.fdroid.ui.discover.discoverEntry
import org.fdroid.ui.history.History
import org.fdroid.ui.history.HistoryViewModel
import org.fdroid.ui.lists.appListEntry
import org.fdroid.ui.navigation.IntentRouter
import org.fdroid.ui.navigation.MainNavKey
import org.fdroid.ui.navigation.NavigationKey
import org.fdroid.ui.navigation.Navigator
import org.fdroid.ui.navigation.extraNavigationEntries
import org.fdroid.ui.navigation.rememberNavigationState
import org.fdroid.ui.navigation.toEntries
import org.fdroid.ui.navigation.topLevelRoutes
import org.fdroid.ui.onboarding.MainOnboardingPermissions
import org.fdroid.ui.onboarding.MainOnboardingWelcome
import org.fdroid.ui.repositories.repoEntry
import org.fdroid.ui.search.GlobalSearch
import org.fdroid.ui.search.SearchActions
import org.fdroid.ui.search.SearchInfo
import org.fdroid.ui.search.SearchResults
import org.fdroid.ui.search.SearchViewModel
import org.fdroid.ui.settings.Settings
import org.fdroid.ui.settings.SettingsViewModel

@OptIn(ExperimentalMaterial3AdaptiveApi::class)
@Composable
fun Main(onListeningForIntent: () -> Unit = {}) {
  val navigationState =
    rememberNavigationState(startRoute = NavigationKey.Discover, topLevelRoutes = topLevelRoutes)
  val navigator = remember { Navigator(navigationState) }
  // set up intent routing by listening to new intents from activity
  val activity = (LocalActivity.current as ComponentActivity)
  DisposableEffect(navigator) {
    val intentListener = IntentRouter(navigator)
    activity.addOnNewIntentListener(intentListener)
    onListeningForIntent() // call this to get informed about initial intents we have missed
    onDispose { activity.removeOnNewIntentListener(intentListener) }
  }
  // Override the defaults so that there isn't a horizontal space between the panes.
  val windowAdaptiveInfo = currentWindowAdaptiveInfo()
  val directive =
    remember(windowAdaptiveInfo) {
      calculatePaneScaffoldDirective(windowAdaptiveInfo).copy(horizontalPartitionSpacerSize = 2.dp)
    }
  val isBigScreen = directive.maxHorizontalPartitions > 1
  var showSearchKeyboard by remember { mutableStateOf(false) }

  val viewModel = hiltViewModel<MainViewModel>()
  val mainModel = viewModel.mainModel.collectAsStateWithLifecycle().value

  val entryProvider: (NavKey) -> NavEntry<NavKey> = entryProvider {
    entry<NavigationKey.MainOnboardingWelcome> {
      MainOnboardingWelcome(
        networkState = mainModel.networkState,
        onNav = { navKey -> navigator.replaceLast(navKey) },
      )
    }
    entry<NavigationKey.MainOnboardingPermissions> {
      MainOnboardingPermissions(
        mainOnboardingState = mainModel.mainOnboardingState,
        reCheckPermissions = viewModel::refreshMainOnboardingState,
        onNav = { navKey -> navigator.replaceLast(navKey) },
      )
    }
    discoverEntry(navigator)
    myAppsEntry(navigator, isBigScreen)
    appDetailsEntry(navigator, isBigScreen)
    appListEntry(navigator, isBigScreen)
    repoEntry(navigator, isBigScreen)
    entry<NavigationKey.Search>(
      metadata = ListDetailSceneStrategy.listPane("appdetails") { NoAppSelected() },
    ) {
      val viewModel = hiltViewModel<SearchViewModel>()
      GlobalSearch(
        info =
          object : SearchInfo {
            override val searchResults: SearchResults? =
              viewModel.searchResults.collectAsStateWithLifecycle().value
            override val savedSearches: List<SavedSearch>? =
              viewModel.savedSearchesFlow.collectAsStateWithLifecycle().value
            override val categories: List<CategoryItem>? =
              viewModel.categories.collectAsStateWithLifecycle(null).value
            override val autoShowKeyboard: Boolean =
              viewModel.autoShowKeyboard.collectAsStateWithLifecycle().value
            override val showKeyboard: Boolean = showSearchKeyboard
            override val actions: SearchActions = viewModel

            override fun onKeyboardShown() {
              showSearchKeyboard = false
            }
          },
        onNav = { navKey -> navigator.navigate(navKey) },
        onBack = { navigator.goBack() },
      )
    }
    entry(NavigationKey.Settings) {
      val viewModel = hiltViewModel<SettingsViewModel>()
      Settings(
        model = viewModel.model,
        onChangeAppIcon = viewModel::onChangeAppIcon,
        onSaveLogcat = {
          viewModel.onSaveLogcat(it)
          navigator.goBack()
        },
        onBackClicked = { navigator.goBack() },
      )
    }
    entry(NavigationKey.InstallationHistory) {
      val viewModel = hiltViewModel<HistoryViewModel>()
      History(
        items = viewModel.items.collectAsStateWithLifecycle().value,
        enabled = viewModel.useInstallHistory.collectAsStateWithLifecycle(null).value,
        onEnabled = viewModel::useInstallHistory,
        onDeleteAll = viewModel::deleteHistory,
        onNav = { navKey -> navigator.navigate(navKey) },
        onBackClicked = { navigator.goBack() },
      )
    }
    entry(key = NavigationKey.About, metadata = ListDetailSceneStrategy.detailPane("appdetails")) {
      About(
        onBackClicked =
          if (isBigScreen) null
          else {
            { navigator.goBack() }
          },
      )
    }
    // flavor specific navigation destinations go here
    extraNavigationEntries(navigator)
  }
  // show main onboarding, if first start, or permissions are missing
  var hasShownMainOnboarding by rememberSaveable { mutableStateOf(false) }
  LaunchedEffect(mainModel.mainOnboardingState.show) {
    if (!hasShownMainOnboarding && mainModel.mainOnboardingState.isFirstStart) {
      navigator.replaceLast(NavigationKey.MainOnboardingWelcome)
      hasShownMainOnboarding = true
    } else if (
      !hasShownMainOnboarding && !mainModel.mainOnboardingState.permissionState.acceptable
    ) {
      navigator.replaceLast(NavigationKey.MainOnboardingPermissions)
      hasShownMainOnboarding = true
    }
  }
  MainContent(
    model = mainModel,
    navEntries = navigationState.toEntries(entryProvider),
    directive = directive,
    isBigScreen = isBigScreen,
    showBottomBar = !isBigScreen && navigator.last is MainNavKey,
    currentNavKey = navigationState.topLevelRoute,
    onOnboardingSeen = viewModel::onOnboardingSeen,
    onNav = {
      // don't navigate, if we are already on the selected top level route
      if (navigationState.topLevelRoute == it) {
        if (navigationState.topLevelRoute == NavigationKey.Search) {
          // double tapping the search brings up the keyboard
          showSearchKeyboard = true
        }
      } else {
        navigator.navigate(it)
      }
    },
    onBack = navigator::goBack,
  )
}
