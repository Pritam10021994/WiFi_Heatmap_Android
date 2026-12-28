package com.marquis.wifiheatmap

import android.Manifest
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.marquis.wifiheatmap.data.TestSession
import com.marquis.wifiheatmap.ui.HeatmapTheme
import com.marquis.wifiheatmap.ui.screens.CdScreen
import com.marquis.wifiheatmap.ui.screens.HomeScreen
import com.marquis.wifiheatmap.ui.screens.LoginScreen
import com.marquis.wifiheatmap.ui.screens.OntDetailsScreen
import com.marquis.wifiheatmap.ui.screens.PlanScreen
import com.marquis.wifiheatmap.ui.screens.RadioScreen
import com.marquis.wifiheatmap.ui.screens.ResultScreen
import com.marquis.wifiheatmap.ui.screens.SettingsScreen
import com.marquis.wifiheatmap.ui.screens.SurveyScreen

object Routes {
    const val LOGIN = "login"
    const val HOME = "home"
    const val ONT = "ont"
    const val PLAN = "plan"
    const val SURVEY = "survey"
    const val RESULT = "result"
    const val RADIO = "radio"
    const val SETTINGS = "settings"
    const val CD = "cd"
    const val UX = "ux"
    const val MESH = "mesh"
    const val BOOT = "boot"
    const val SEC = "sec"
}

class MainActivity : ComponentActivity() {
    private val vm: AppViewModel by viewModels()

    companion object {
        /** Deep link from notifications: "ux" opens Test 5. */
        const val EXTRA_OPEN = "open"
        val openRequest = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra(EXTRA_OPEN)?.let { openRequest.value = it }
    }

    override fun onResume() {
        super.onResume()
        com.marquis.wifiheatmap.cd.TestRuntime.get(this).onAppVisible()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // starts the Test Case 3 runtime (resumes slave mode if it was on)
        com.marquis.wifiheatmap.cd.TestRuntime.get(this)
        intent?.getStringExtra(EXTRA_OPEN)?.let { openRequest.value = it }
        setContent {
            HeatmapTheme {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    PermissionGate()
                    AppRoot(vm)
                }
            }
        }
    }
}

@Composable
private fun PermissionGate() {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val perms = buildList {
        add(Manifest.permission.ACCESS_FINE_LOCATION)
        add(Manifest.permission.ACCESS_COARSE_LOCATION)
        add(Manifest.permission.READ_PHONE_STATE)
        if (Build.VERSION.SDK_INT <= 29) add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.NEARBY_WIFI_DEVICES)
    }.toTypedArray()
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { askBatteryExemptionOnce(ctx) }
    LaunchedEffect(Unit) { launcher.launch(perms) }
}

/** Battery savers pause long tests when the app is minimized; Android shows its own yes / no dialog, asked only once. */
@android.annotation.SuppressLint("BatteryLife")
private fun askBatteryExemptionOnce(ctx: android.content.Context) {
    val prefs = ctx.getSharedPreferences("setup", android.content.Context.MODE_PRIVATE)
    val pm = ctx.getSystemService(android.os.PowerManager::class.java)
    if (prefs.getBoolean("batteryAsked", false) || pm.isIgnoringBatteryOptimizations(ctx.packageName)) return
    prefs.edit().putBoolean("batteryAsked", true).apply()
    runCatching {
        ctx.startActivity(android.content.Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, android.net.Uri.parse("package:${ctx.packageName}")))
    }
}

/** Where to resume an existing survey. */
fun resumeRoute(s: TestSession): String = when {
    s.heatmapFile != null -> Routes.RESULT
    s.points.any { it.captured } -> Routes.SURVEY
    s.floorPlanFile != null -> Routes.PLAN
    else -> Routes.ONT
}

@Composable
private fun AppRoot(vm: AppViewModel) {
    val nav: NavHostController = rememberNavController()
    val start = remember { if (vm.user.value == null) Routes.LOGIN else Routes.HOME }
    val busy by vm.busy.collectAsStateWithLifecycle()
    val snack = remember { SnackbarHostState() }

    LaunchedEffect(Unit) { vm.messages.collect { snack.showSnackbar(it) } }
    val ctx = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(Unit) {
        com.marquis.wifiheatmap.cd.TestRuntime.get(ctx).slave.identify.collect { vm.toast("📣 Master is identifying this phone") }
    }

    val open by MainActivity.openRequest.collectAsStateWithLifecycle()
    LaunchedEffect(open) {
        if (open == "ux" && vm.user.value != null) { MainActivity.openRequest.value = null; runCatching { nav.navigate(Routes.UX) { launchSingleTop = true } } }
    }

    Box(Modifier.fillMaxSize()) {
        NavHost(nav, startDestination = start) {
            composable(Routes.LOGIN) {
                LoginScreen(vm) {
                    nav.navigate(Routes.HOME) { popUpTo(Routes.LOGIN) { inclusive = true } }
                }
            }
            composable(Routes.HOME) {
                HomeScreen(
                    vm = vm,
                    onNewSurvey = { vm.newSession(); nav.navigate(Routes.ONT) },
                    onOpen = { id -> vm.open(id) { s -> nav.navigate(resumeRoute(s)) } },
                    onRadio = { nav.navigate(Routes.RADIO) },
                    onConnDisc = { nav.navigate(Routes.CD) },
                    onSteering = { nav.navigate(Routes.UX) },
                    onMesh = { nav.navigate(Routes.MESH) },
                    onBootup = { nav.navigate(Routes.BOOT) },
                    onSecurity = { nav.navigate(Routes.SEC) },
                    onSettings = { nav.navigate(Routes.SETTINGS) },
                    onLogout = {
                        vm.logout()
                        nav.navigate(Routes.LOGIN) { popUpTo(0) { inclusive = true } }
                    },
                )
            }
            composable(Routes.ONT) { OntDetailsScreen(vm, onBack = { nav.popBackStack() }, onNext = { nav.navigate(Routes.PLAN) }) }
            composable(Routes.PLAN) {
                PlanScreen(vm, onBack = { nav.popBackStack() }, onStart = { vm.beginSurvey(); nav.navigate(Routes.SURVEY) })
            }
            composable(Routes.SURVEY) {
                SurveyScreen(
                    vm, onBack = { nav.popBackStack() },
                    onEditPlan = { nav.navigate(Routes.PLAN) },
                    onDone = { nav.navigate(Routes.RESULT) },
                )
            }
            composable(Routes.RESULT) {
                ResultScreen(
                    vm,
                    onBack = { nav.popBackStack() },
                    onHome = { nav.navigate(Routes.HOME) { popUpTo(Routes.HOME) { inclusive = true } } },
                    onEditSurvey = { nav.navigate(Routes.SURVEY) },
                )
            }
            composable(Routes.RADIO) { RadioScreen(vm, onBack = { nav.popBackStack() }) }
            composable(Routes.SETTINGS) { SettingsScreen(vm, onBack = { nav.popBackStack() }) }
            composable(Routes.CD) { CdScreen(vm, onBack = { nav.popBackStack() }) }
            composable(Routes.BOOT) { com.marquis.wifiheatmap.ui.screens.BootScreen(vm, onBack = { nav.popBackStack() }) }
            composable(Routes.UX) { com.marquis.wifiheatmap.ui.screens.UxScreen(vm, onBack = { nav.popBackStack() }) }
            composable(Routes.MESH) { com.marquis.wifiheatmap.ui.screens.MeshScreen(vm, onBack = { nav.popBackStack() }) }
            composable(Routes.SEC) { com.marquis.wifiheatmap.ui.screens.SecScreen(vm, onBack = { nav.popBackStack() }) }
        }

        SnackbarHost(
            snack,
            Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(bottom = 96.dp, start = 12.dp, end = 12.dp),
        )

        busy?.let { text ->
            Dialog(onDismissRequest = {}) {
                Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                    Column(Modifier.padding(28.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator()
                        Spacer(Modifier.height(16.dp))
                        Text(text, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
    }
}
