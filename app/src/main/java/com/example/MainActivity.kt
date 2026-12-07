package com.example

import android.Manifest
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import androidx.navigation.compose.rememberNavController
import com.example.ui.components.KavyaSideMenu
import com.example.ui.navigation.AppNavGraph
import com.example.ui.navigation.LocalDrawerState
import com.example.ui.theme.*
import com.example.viewmodel.KavyaViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

private sealed interface StartupState {
  data object Loading : StartupState
  data class Ready(val viewModel: KavyaViewModel) : StartupState
  data class Failed(val report: String) : StartupState
}

class MainActivity : ComponentActivity() {
  private val viewModel: KavyaViewModel by viewModels()

  companion object {
    private const val TAG = "MainActivity"
    const val EXTRA_OPEN_ROUTE = "open_route"
  }

  private val pendingDeepLinkRoute = mutableStateOf<String?>(null)

  private val permissionLauncher = registerForActivityResult(
    ActivityResultContracts.RequestMultiplePermissions()
  ) { permissions ->
    Log.d(TAG, "Permissions result: $permissions")
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    pendingDeepLinkRoute.value = intent?.getStringExtra(EXTRA_OPEN_ROUTE)
    handleOAuthRedirectIfNeeded(intent)

    setContent {
      var startupState by remember { mutableStateOf<StartupState>(StartupState.Loading) }

      // Draw a lightweight first frame before creating the large AI/agent dependency graph.
      LaunchedEffect(Unit) {
        withFrameNanos { }
        try {
          com.example.security.SecureStorage.warmUpFallbackKeyAsync(this@MainActivity)
          com.example.orchestrator.AiAuthorityGateway.invalidateAllOnStartup()
          val initializedViewModel = viewModel
          startupState = StartupState.Ready(initializedViewModel)
          runCatching { requestAppPermissions() }
            .onFailure { Log.w(TAG, "Permission prompt could not be shown: ${it.javaClass.simpleName}") }
        } catch (failure: Throwable) {
          if (failure is VirtualMachineError || failure is ThreadDeath) throw failure
          val report = buildString {
            appendLine("Kavya startup initialization failed")
            appendLine("Android SDK: ${Build.VERSION.SDK_INT}")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("Exception: ${failure.javaClass.name}")
            appendLine("Message: ${failure.message ?: "(no message)"}")
            appendLine()
            append(Log.getStackTraceString(failure))
          }.replace(Regex("AIza[0-9A-Za-z_-]{20,}"), "[REDACTED_API_KEY]")
            .replace(Regex("(?i)(Bearer\\s+)[A-Za-z0-9._~-]+"), "$1[REDACTED]")
          Log.e(TAG, "Kavya startup initialization failed", failure)
          runCatching {
            openFileOutput("kavya_startup_failure.txt", MODE_PRIVATE).bufferedWriter().use { it.write(report) }
          }
          startupState = StartupState.Failed(report)
        }
      }

      MyApplicationTheme {
        when (val state = startupState) {
          StartupState.Loading -> {
            Box(
              modifier = Modifier.fillMaxSize().background(Background),
              contentAlignment = Alignment.Center
            ) {
              CircularProgressIndicator(color = AccentCyan)
            }
          }
          is StartupState.Failed -> {
            val clipboard = LocalClipboardManager.current
            Column(
              modifier = Modifier.fillMaxSize().background(Background).padding(20.dp),
              verticalArrangement = Arrangement.Center,
              horizontalAlignment = Alignment.CenterHorizontally
            ) {
              Text("Kavya could not finish starting", style = MaterialTheme.typography.titleLarge, color = TextPrimary)
              Spacer(Modifier.height(10.dp))
              Text(
                "A startup error was caught instead of closing the app. Copy the diagnostic report and share it.",
                color = TextPrimary
              )
              Spacer(Modifier.height(14.dp))
              Button(onClick = { clipboard.setText(AnnotatedString(state.report)) }) {
                Text("COPY DIAGNOSTIC REPORT")
              }
              Spacer(Modifier.height(14.dp))
              Text(
                state.report,
                modifier = Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
                color = TextPrimary,
                style = MaterialTheme.typography.bodySmall
              )
            }
          }
          is StartupState.Ready -> {
            val navController = rememberNavController()
            val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
            val scope = rememberCoroutineScope()
            val deepLinkTarget by pendingDeepLinkRoute

            LaunchedEffect(deepLinkTarget) {
              val target = deepLinkTarget
              if (!target.isNullOrBlank()) {
                navController.navigate(target) { launchSingleTop = true }
                pendingDeepLinkRoute.value = null
              }
            }

            CompositionLocalProvider(LocalDrawerState provides drawerState) {
              ModalNavigationDrawer(
                drawerState = drawerState,
                scrimColor = Color(0x5C000000),
                drawerContent = {
                  ModalDrawerSheet(
                    drawerContainerColor = Color.Transparent,
                    drawerTonalElevation = 0.dp,
                    windowInsets = WindowInsets(0),
                    modifier = Modifier
                      .fillMaxHeight()
                      .fillMaxWidth(0.82f)
                      .widthIn(max = 336.dp)
                  ) {
                    KavyaSideMenu(
                      navController = navController,
                      drawerState = drawerState,
                      scope = scope
                    )
                  }
                }
              ) {
                val isDrawerOpen = drawerState.isOpen || drawerState.targetValue == DrawerValue.Open
                val blurModifier = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && isDrawerOpen) {
                  Modifier.graphicsLayer {
                    renderEffect = android.graphics.RenderEffect.createBlurEffect(
                      18f, 18f, android.graphics.Shader.TileMode.CLAMP
                    ).asComposeRenderEffect()
                  }
                } else Modifier

                Box(modifier = Modifier.fillMaxSize()) {
                  Scaffold(
                    containerColor = Background,
                    contentWindowInsets = WindowInsets(0),
                    modifier = Modifier.fillMaxSize().then(blurModifier)
                  ) { innerPadding ->
                    AppNavGraph(
                      navController = navController,
                      viewModel = state.viewModel,
                      modifier = Modifier.padding(innerPadding)
                    )
                  }
                }
              }
            }
          }
        }
      }
    }
  }

  private fun handleOAuthRedirectIfNeeded(intent: android.content.Intent?) {
    val data = intent?.data ?: return
    if (data.scheme == "kavya" && data.host == "oauth") {
      pendingDeepLinkRoute.value = "kucp_dashboard"
      lifecycleScope.launch(Dispatchers.IO) {
        try {
          com.example.kucp.KucpGateway.getInstance(this@MainActivity).completeOAuthCallback(data)
        } catch (e: Exception) {
          Log.w(TAG, "KUCP OAuth callback error: ${e.javaClass.simpleName}")
        }
      }
    }
  }

  private fun requestAppPermissions() {
    val permissions = mutableListOf<String>()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      permissions.add(Manifest.permission.POST_NOTIFICATIONS)
    }

    val missing = permissions.filter {
      androidx.core.content.ContextCompat.checkSelfPermission(this, it) != android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    if (missing.isNotEmpty()) {
      permissionLauncher.launch(missing.toTypedArray())
    }
  }

  override fun onResume() {
    super.onResume()
    com.example.state.KavyaStateManager.isActivityVisible = true
    runCatching {
      com.example.visual.JarvisOverlayController.syncFloatingOrbFromPreferences(this)
    }.onFailure {
      Log.w(TAG, "Floating orb restore skipped: ${it.javaClass.simpleName}")
    }
  }

  override fun onPause() {
    super.onPause()
    com.example.state.KavyaStateManager.isActivityVisible = false
  }

  override fun onNewIntent(intent: android.content.Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    pendingDeepLinkRoute.value = intent.getStringExtra(EXTRA_OPEN_ROUTE)
    handleOAuthRedirectIfNeeded(intent)
  }

  override fun onTrimMemory(level: Int) {
    super.onTrimMemory(level)
    com.example.ai.offline.Gemma4E4BEngine.getInstance(this).onTrimMemory(level)
    com.example.ai.offline.OnDeviceVisionOrchestrator.getInstance(this).onTrimMemory(level)
    com.example.vision.VisualizationOrchestrator.onTrimMemory(level)
  }
}
