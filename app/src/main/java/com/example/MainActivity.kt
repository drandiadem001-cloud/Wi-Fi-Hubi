package com.example

import android.content.Intent
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.core.app.ActivityCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.control.DrandiControlManager
import com.example.domain.model.AppLanguage
import com.example.domain.model.AppScreen
import com.example.ui.navigation.WiFiHubNavHost
import com.example.ui.theme.IosColors
import com.example.ui.theme.WiFiHubTheme
import com.example.ui.viewmodel.WiFiHubViewModel
import com.example.util.LocaleHelper
import com.example.util.PermissionHelper

class MainActivity : ComponentActivity() {

  private val viewModel: WiFiHubViewModel by viewModels()

  override fun onCreate(savedInstanceState: Bundle?) {
    val splashScreen = installSplashScreen()
    super.onCreate(savedInstanceState)
    splashScreen.setKeepOnScreenCondition { !viewModel.startupReady.value }
    enableEdgeToEdge()

    setContent {
      val startupReady by viewModel.startupReady.collectAsStateWithLifecycle()
      val currentScreen by viewModel.currentScreen.collectAsStateWithLifecycle()
      val uiState by viewModel.uiState.collectAsStateWithLifecycle()
      val baseContext = LocalContext.current
      val lifecycleOwner = LocalLifecycleOwner.current

      var permissionDenied by rememberSaveable { mutableStateOf(false) }
      var permanentlyDenied by rememberSaveable { mutableStateOf(false) }
      var requestedOnce by rememberSaveable { mutableStateOf(false) }
      var pendingAdBlockerEnable by rememberSaveable { mutableStateOf(false) }
      var isVpnPromptShowing by rememberSaveable { mutableStateOf(false) }

      val permissionLauncher =
        rememberLauncherForActivityResult(
          contract = ActivityResultContracts.RequestMultiplePermissions()
        ) { results ->
          val allGranted = results.values.all { it }
          viewModel.onPermissionUpdated()
          if (allGranted || PermissionHelper.hasScanPermissions(this)) {
            permissionDenied = false
            permanentlyDenied = false
            viewModel.completeOnboarding()
          } else {
            permissionDenied = true
            val canShowRationale =
              PermissionHelper.requiredScanPermissions().any { perm ->
                ActivityCompat.shouldShowRequestPermissionRationale(this, perm)
              }
            permanentlyDenied = requestedOnce && !canShowRationale
          }
        }

      var pendingHotspotSsid by rememberSaveable { mutableStateOf("") }
      var pendingHotspotSecurityName by rememberSaveable { mutableStateOf("PASSWORD") }
      var pendingHotspotPassword by rememberSaveable { mutableStateOf("") }

      val hotspotPermissionLauncher =
        rememberLauncherForActivityResult(
          contract = ActivityResultContracts.RequestMultiplePermissions()
        ) {
          if (PermissionHelper.hasHotspotPermissions(this)) {
            viewModel.toggleHotspotWithConfig(
              enable = true,
              ssid = pendingHotspotSsid,
              securityType = com.example.domain.model.HotspotSecurityType.fromName(pendingHotspotSecurityName),
              password = pendingHotspotPassword,
            )
          }
        }

      val vpnConsentLauncher =
        rememberLauncherForActivityResult(
          contract = ActivityResultContracts.StartActivityForResult()
        ) { result ->
          val enableAdBlock = pendingAdBlockerEnable
          pendingAdBlockerEnable = false
          isVpnPromptShowing = false
          if (result.resultCode == RESULT_OK) {
            viewModel.onVpnConsentGranted(enableAdBlocker = enableAdBlock)
          } else {
            viewModel.onVpnConsentDeclined(fromAdBlockerToggle = enableAdBlock)
          }
        }

      val latestCurrentScreen by rememberUpdatedState(currentScreen)
      DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
          if (event == Lifecycle.Event.ON_RESUME) {
            viewModel.onResumeCheck()
            if (
              latestCurrentScreen == AppScreen.Onboarding &&
                PermissionHelper.hasScanPermissions(this@MainActivity)
            ) {
              viewModel.completeOnboarding()
            }
          } else if (event == Lifecycle.Event.ON_PAUSE) {
            viewModel.onPauseCheck()
          }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
      }

      if (!startupReady) {
        Box(modifier = Modifier.fillMaxSize().background(IosColors.Background))
        return@setContent
      }

      val localizedContext =
        remember(uiState.language, baseContext) {
          LocaleHelper.localizedContext(baseContext, uiState.language)
        }
      val layoutDirection =
        if (uiState.language == AppLanguage.ARABIC) LayoutDirection.Rtl else LayoutDirection.Ltr

      CompositionLocalProvider(
        LocalContext provides localizedContext,
        LocalConfiguration provides localizedContext.resources.configuration,
        LocalLayoutDirection provides layoutDirection,
      ) {
        WiFiHubTheme(language = uiState.language) {
          WiFiHubNavHost(
            uiState = uiState,
            currentScreen = currentScreen,
            permissionDenied = permissionDenied,
            permanentlyDenied = permanentlyDenied,
            onNavigate = viewModel::navigateTo,
            onRequestPermission = {
              requestedOnce = true
              permissionLauncher.launch(PermissionHelper.requiredScanPermissions())
            },
            onOpenAppSettings = {
              val intent =
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                  data = Uri.fromParts("package", packageName, null)
                }
              startActivity(intent)
            },
            onEnableWifi = {
              val panelIntent =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                  Intent(Settings.Panel.ACTION_WIFI)
                } else {
                  Intent(Settings.ACTION_WIFI_SETTINGS)
                }
              startActivity(panelIntent)
            },
            onSelectLanguage = viewModel::setLanguage,
            onConnect = viewModel::connectToNetwork,
            onConnectSavedOrPrompt = viewModel::connectWithSavedOrPrompt,
            onCancelConnect = viewModel::cancelConnection,
            onClearConnectError = viewModel::clearConnectError,
            onRenameNetwork = viewModel::renameNetwork,
            onChangeIdentity = viewModel::changeIdentity,
            onForgetNetwork = { ssid -> viewModel.forgetNetwork(ssid) {} },
            onToggleAdBlocker = { enable ->
              if (enable) {
                val prepareIntent = VpnService.prepare(this@MainActivity)
                if (prepareIntent != null && !isVpnPromptShowing) {
                  pendingAdBlockerEnable = true
                  isVpnPromptShowing = true
                  vpnConsentLauncher.launch(prepareIntent)
                } else if (prepareIntent == null) {
                  viewModel.setAdBlockerEnabled(true)
                }
              } else {
                viewModel.setAdBlockerEnabled(false)
              }
            },
            onToggleHideWifiIcon = viewModel::setHideWifiStatusIcon,
            onToggleHotspot = { enable, ssid, securityType, password ->
              if (enable && !PermissionHelper.hasHotspotPermissions(this@MainActivity)) {
                pendingHotspotSsid = ssid
                pendingHotspotSecurityName = securityType.name
                pendingHotspotPassword = password
                hotspotPermissionLauncher.launch(PermissionHelper.requiredHotspotPermissions())
              } else {
                viewModel.toggleHotspotWithConfig(enable, ssid, securityType, password)
              }
            },
            onSaveHotspotConfig = viewModel::saveHotspotConfig,
            onClearHotspotError = viewModel::clearHotspotError,
            onSubmitActivationKey = viewModel::submitActivationKey,
            onRetryControlSync = viewModel::retryControlSync,
            onOpenUpdateUrl = { url ->
              val sanitized = DrandiControlManager.sanitizeHttpsUrl(url)
              if (sanitized != null) {
                runCatching {
                  startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(sanitized)))
                }
              }
            },
          )
        }
      }
    }
  }
}
