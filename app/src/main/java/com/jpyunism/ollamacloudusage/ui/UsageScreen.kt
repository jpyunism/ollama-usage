package com.jpyunism.ollamacloudusage.ui

import com.jpyunism.ollamacloudusage.core.ui.R
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.BarChart
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.Button
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.Lifecycle
import com.jpyunism.ollamacloudusage.UsageViewModel
import com.jpyunism.ollamacloudusage.UpdaterService
import com.jpyunism.ollamacloudusage.DownloadState
import com.jpyunism.ollamacloudusage.CookieExpiry

enum class Tab(val labelRes: Int, val icon: ImageVector, val selectedIcon: ImageVector) {
    Usage(R.string.tab_usage, Icons.Outlined.Speed, Icons.Filled.Speed),
    Stats(R.string.tab_stats, Icons.Outlined.BarChart, Icons.Filled.BarChart),
    Settings(R.string.tab_settings, Icons.Outlined.Settings, Icons.Filled.Settings),
}

fun pageForTab(tab: Tab): Int = Tab.entries.indexOf(tab).let { if (it < 0) 0 else it }

fun tabForPage(page: Int): Tab = Tab.entries.getOrElse(page) { Tab.Usage }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UsageScreen(vm: UsageViewModel) {
    val state by vm.uiState.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val update by vm.update.collectAsStateWithLifecycle()
    val download by vm.download.collectAsStateWithLifecycle()
    val history by vm.history.collectAsStateWithLifecycle()
    val isRefreshing by vm.isRefreshing.collectAsStateWithLifecycle()
    val cookieExpiry by vm.cookieExpiry.collectAsStateWithLifecycle()
    val pagerState = rememberPagerState(pageCount = { Tab.entries.size })
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    var settingsSaveJob by remember { mutableStateOf<Job?>(null) }
    val settingsSavedMessage = stringResource(R.string.settings_saved)

    // Debounce de 1 s: cada cambio de configuración reinicia el timer y al
    // final muestra el snackbar temporal "Configuración guardada".
    val onSettingsChanged: () -> Unit = {
        settingsSaveJob?.cancel()
        settingsSaveJob = scope.launch {
            delay(1000)
            snackbarHostState.showSnackbar(
                message = settingsSavedMessage,
                duration = SnackbarDuration.Short,
            )
        }
    }

    // Al volver del ajuste "Instalar apps desconocidas" con el permiso ya
    // concedido, retoma la descarga sin obligar a tocar Actualizar de nuevo.
    LaunchedEffect(lifecycleState, download, update) {
        val pending = update
        if (lifecycleState == Lifecycle.State.RESUMED &&
            pending != null &&
            download is DownloadState.NeedsPermission &&
            UpdaterService.canRequestPackageInstalls(context)
        ) {
            vm.startUpdateDownload(pending)
        }
    }

    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            CenterAlignedTopAppBar(
                title = { Text(stringResource(R.string.app_name), fontWeight = FontWeight.SemiBold) },
            )
        },
        bottomBar = {
            NavigationBar {
                Tab.entries.forEachIndexed { index, t ->
                    NavigationBarItem(
                        selected = pagerState.currentPage == index,
                        onClick = { scope.launch { pagerState.animateScrollToPage(index) } },
                        icon = {
                            Icon(
                                if (pagerState.currentPage == index) t.selectedIcon else t.icon,
                                contentDescription = stringResource(t.labelRes),
                            )
                        },
                        label = { Text(stringResource(t.labelRes)) },
                    )
                }
            }
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding)
                .imePadding(),
        ) {
            Column(Modifier.fillMaxSize()) {
                if (update != null && download !is DownloadState.Downloading) {
                    UpdateBanner(
                        version = update!!.versionName,
                        needsPermission = download is DownloadState.NeedsPermission,
                        onClick = {
                            if (download is DownloadState.NeedsPermission) {
                                UpdaterService.openInstallPermissionSettings(context)
                            } else {
                                vm.startUpdateDownload(update!!)
                            }
                        },
                    )
                }
                // Recordatorio proactivo de cookie (issue #62): banner con CTA
                // para renovar cuando la cookie está por expirar o expiró.
                if (cookieExpiry.status != CookieExpiry.Status.OK) {
                    CookieExpiryBanner(
                        expired = cookieExpiry.status == CookieExpiry.Status.EXPIRED,
                        daysRemaining = cookieExpiry.daysRemaining,
                        onRenew = { vm.renewCookie() },
                    )
                }
                HorizontalPager(
                    state = pagerState,
                    // Solo la página visible se compone. Con `size - 1` las tres
                    // pestañas estaban siempre compuestas: Estadísticas
                    // recalculaba su bloque completo aunque el usuario estuviera
                    // en Uso o Ajustes (auditoría 2026-12, H2).
                    beyondViewportPageCount = 0,
                    modifier = Modifier.fillMaxSize(),
                ) { page ->
                    when (tabForPage(page)) {
                        Tab.Usage -> UsageTab(vm, state, isRefreshing)
                        Tab.Stats -> StatsTab(history, isRefreshing, onRefresh = { vm.refresh(fromPull = true) })
                        Tab.Settings -> SettingsTab(vm, settings, onSettingsChanged)
                    }
                }
            }
        }
    }
}

@Composable
private fun UpdateBanner(version: String, needsPermission: Boolean, onClick: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
        ),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = if (needsPermission) {
                    stringResource(R.string.update_needs_permission_message)
                } else {
                    stringResource(R.string.update_available, version)
                },
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            Button(onClick = onClick) {
                Text(
                    if (needsPermission) {
                        stringResource(R.string.update_install_permission)
                    } else {
                        stringResource(R.string.update_install)
                    },
                )
            }
        }
    }
}

/**
 * Banner persistente del recordatorio proactivo de cookie (issue #62).
 * Aparece solo cuando la cookie está por expirar (< 3 días) o ya expiró, y
 * ofrece el CTA "Renovar ahora" que abre el WebView de login. Material 3.
 */
@Composable
private fun CookieExpiryBanner(
    expired: Boolean,
    daysRemaining: Long,
    onRenew: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (expired) {
                MaterialTheme.colorScheme.errorContainer
            } else {
                MaterialTheme.colorScheme.tertiaryContainer
            },
        ),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    stringResource(R.string.cookie_expiring_soon),
                    style = MaterialTheme.typography.titleSmall,
                    color = if (expired) {
                        MaterialTheme.colorScheme.onErrorContainer
                    } else {
                        MaterialTheme.colorScheme.onTertiaryContainer
                    },
                )
                if (!expired) {
                    Text(
                        stringResource(R.string.cookie_expiring_days, daysRemaining),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (expired) {
                            MaterialTheme.colorScheme.onErrorContainer
                        } else {
                            MaterialTheme.colorScheme.onTertiaryContainer
                        },
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            Button(onClick = onRenew) {
                Text(stringResource(R.string.cookie_renew_now))
            }
        }
    }
}
