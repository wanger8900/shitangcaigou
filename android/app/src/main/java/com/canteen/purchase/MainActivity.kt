package com.canteen.purchase

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.foundation.layout.*
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.canteen.purchase.ui.AccountSyncScreen
import com.canteen.purchase.ui.CanteenPalette
import com.canteen.purchase.ui.CommonItemsScreen
import com.canteen.purchase.ui.CanteenTheme
import com.canteen.purchase.ui.NewOrderScreen
import com.canteen.purchase.ui.OrderDetailScreen
import com.canteen.purchase.ui.PendingScreen
import com.canteen.purchase.ui.RecordsScreen
import com.canteen.purchase.ui.rememberRecordsUiState

sealed interface AppScreen {
    /** 记采购 tab（orderNo=null）或从记录打开的草稿编辑（orderNo!=null，focusLineNo 直达被点物品）。 */
    data class EditOrder(val orderNo: String?, val focusLineNo: Int? = null) : AppScreen
    data object Pending : AppScreen
    data object Records : AppScreen
    data object Account : AppScreen
    data object CommonItems : AppScreen
    data class Detail(
        val orderNo: String,
        val focusLineNo: Int? = null,
        /** edit=从记录点物品进入编辑/更正；reweigh=从待办直接进入复称。 */
        val focusAction: String = "edit"
    ) : AppScreen
}

private enum class MainTab(val label: String, val icon: Int) {
    New("记采购", R.drawable.ic_purchase),
    Pending("待办", R.drawable.ic_pending),
    Records("记录", R.drawable.ic_orders),
    Mine("我的", R.drawable.ic_account)
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 仅测试进程内可传入 test_font_scale 验证大字号；不读取也不修改系统字体设置。
        val testFontScale = intent.getFloatExtra("test_font_scale", 0f)
        setContent {
            val baseDensity = LocalDensity.current
            val appliedDensity = if (testFontScale > 0f) {
                Density(baseDensity.density, testFontScale)
            } else {
                baseDensity
            }
            CompositionLocalProvider(LocalDensity provides appliedDensity) {
                CanteenTheme {
                    CanteenRoot()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val app = applicationContext as CanteenApp
        // 回到前台立即唤醒自动续传；不依赖用户点击同步或重启应用。
        app.syncManager.requestAutoSync(immediate = true)
    }
}

@Composable
private fun CanteenRoot() {
    val context = LocalContext.current
    val app = context.applicationContext as CanteenApp
    val repository = app.repository
    val syncManager = app.syncManager
    // 完成会话恢复后再决定入口：采购人/离线录入直接进记采购；管理员默认只读记录。
    var screen by remember { mutableStateOf<AppScreen?>(null) }
    var detailBack by remember { mutableStateOf<AppScreen>(AppScreen.Records) }
    val recordsUiState = rememberRecordsUiState()
    val pendingListState = androidx.compose.foundation.lazy.rememberLazyListState()
    val accountListState = androidx.compose.foundation.lazy.rememberLazyListState()
    val session by syncManager.session.collectAsState()

    LaunchedEffect(Unit) {
        syncManager.restore()
        val restored = syncManager.session.value
        if (screen == null) {
            screen = if (restored?.role == "admin") AppScreen.Records else AppScreen.EditOrder(null)
        }
        syncManager.startAutoSync()
        syncManager.requestAutoSync(immediate = true)
    }

    LaunchedEffect(session?.localOwner, session?.role) {
        recordsUiState.resetForSession()
        recordsUiState.listState.scrollToItem(0, 0)
    }

    val currentScreen = screen
    if (currentScreen == null) {
        Surface(color = CanteenPalette.Canvas, modifier = Modifier.fillMaxSize()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
        }
        return
    }
    val activeScreen: AppScreen = currentScreen ?: AppScreen.EditOrder(null)
    val isAdmin = session?.role == "admin"

    BackHandler(enabled = activeScreen !is AppScreen.EditOrder || activeScreen.orderNo != null) {
        screen = when (activeScreen) {
            is AppScreen.Detail -> detailBack
            is AppScreen.EditOrder -> if (activeScreen.orderNo == null) activeScreen else AppScreen.Records
            AppScreen.Pending -> AppScreen.EditOrder(null)
            AppScreen.Records -> if (isAdmin) AppScreen.Records else AppScreen.EditOrder(null)
            AppScreen.Account -> if (isAdmin) AppScreen.Records else AppScreen.EditOrder(null)
            AppScreen.CommonItems -> AppScreen.Account
        }
    }

    val tabBar: @Composable (MainTab) -> Unit = { selected ->
        CanteenBottomBar(
            selected = selected,
            admin = isAdmin,
            onNew = { screen = AppScreen.EditOrder(null) },
            onPending = { screen = AppScreen.Pending },
            onRecords = { screen = AppScreen.Records },
            onAccount = { screen = AppScreen.Account }
        )
    }

    when (val current = activeScreen) {
        is AppScreen.EditOrder -> {
            if (isAdmin) {
                // 管理员为只读角色，不存在记采购入口。
                LaunchedEffect(Unit) { screen = AppScreen.Records }
                return
            }
            key(current.orderNo, current.focusLineNo) {
            NewOrderScreen(
                repository = repository,
                existingOrderNo = current.orderNo,
                initialFocusLineNo = current.focusLineNo,
                session = session,
                onBack = { screen = AppScreen.Records },
                onSaved = { orderNo ->
                    detailBack = AppScreen.EditOrder(null)
                    screen = AppScreen.Detail(orderNo)
                },
                onDraftSaved = { screen = AppScreen.Records },
                onContinueDraft = { draftNo -> screen = AppScreen.EditOrder(draftNo) },
                bottomBar = { tabBar(MainTab.New) }
            )
            }
        }

        AppScreen.Pending -> PendingScreen(
            repository = repository,
            syncManager = syncManager,
            session = session,
            onOpenOrder = { orderNo, focusLineNo, action ->
                detailBack = AppScreen.Pending
                screen = AppScreen.Detail(orderNo, focusLineNo, focusAction = action)
            },
            onOpenMine = { screen = AppScreen.Account },
            bottomBar = { tabBar(MainTab.Pending) },
            listState = pendingListState
        )

        AppScreen.Records -> RecordsScreen(
            repository = repository,
            session = session,
            commonDataStore = app.commonData,
            syncManager = syncManager,
            onOpenOrder = { orderNo, isDraft ->
                if (isDraft) {
                    screen = AppScreen.EditOrder(orderNo)
                } else {
                    detailBack = AppScreen.Records
                    screen = AppScreen.Detail(orderNo)
                }
            },
            onReorder = { },
            onEditDraft = { orderNo -> screen = AppScreen.EditOrder(orderNo) },
            bottomBar = { tabBar(MainTab.Records) },
            uiState = recordsUiState,
            onEditItem = { orderNo, lineNo, isDraft ->
                if (isDraft) {
                    screen = AppScreen.EditOrder(orderNo, lineNo.takeIf { it > 0 })
                } else {
                    detailBack = AppScreen.Records
                    screen = AppScreen.Detail(orderNo, lineNo, focusAction = "edit")
                }
            },
            onViewItem = { orderNo, lineNo, isDraft ->
                if (isDraft) {
                    screen = AppScreen.EditOrder(orderNo, lineNo?.takeIf { it > 0 })
                } else {
                    detailBack = AppScreen.Records
                    screen = AppScreen.Detail(orderNo, lineNo, focusAction = "view")
                }
            }
        )

        AppScreen.Account -> AccountSyncScreen(
            repository = repository,
            syncManager = syncManager,
            bottomBar = { tabBar(MainTab.Mine) },
            onOpenOrder = { orderNo ->
                detailBack = AppScreen.Account
                screen = AppScreen.Detail(orderNo)
            },
            onOpenRecords = { screen = AppScreen.Records },
            onOpenCommonItems = { screen = AppScreen.CommonItems },
            listState = accountListState
        )

        AppScreen.CommonItems -> CommonItemsScreen(
            repository = repository,
            syncManager = syncManager,
            onBack = { screen = AppScreen.Account }
        )

        is AppScreen.Detail -> OrderDetailScreen(
            repository = repository,
            orderNo = current.orderNo,
            onBack = { screen = detailBack },
            syncManager = syncManager,
            initialFocusLineNo = current.focusLineNo,
            focusAction = current.focusAction
        )
    }
}

@Composable
private fun CanteenBottomBar(
    selected: MainTab,
    admin: Boolean,
    onNew: () -> Unit,
    onPending: () -> Unit,
    onRecords: () -> Unit,
    onAccount: () -> Unit
) {
    NavigationBar(
        windowInsets = WindowInsets(0),
        containerColor = Color.White,
        tonalElevation = 0.dp,
        modifier = Modifier.fillMaxWidth().navigationBarsPadding().height(58.dp)
    ) {
        val itemColors = NavigationBarItemDefaults.colors(
            selectedIconColor = CanteenPalette.Primary,
            selectedTextColor = CanteenPalette.Primary,
            indicatorColor = CanteenPalette.PrimarySoft,
            unselectedIconColor = CanteenPalette.InkSecondary,
            unselectedTextColor = CanteenPalette.InkSecondary
        )
        val tabs = if (admin) {
            listOf(MainTab.Records, MainTab.Mine)
        } else {
            listOf(MainTab.New, MainTab.Pending, MainTab.Records, MainTab.Mine)
        }
        tabs.forEach { tab ->
            val onClick = when (tab) {
                MainTab.New -> onNew
                MainTab.Pending -> onPending
                MainTab.Records -> onRecords
                MainTab.Mine -> onAccount
            }
            NavigationBarItem(
                selected = selected == tab,
                onClick = onClick,
                icon = { Icon(painter = painterResource(tab.icon), contentDescription = null) },
                label = { Text(tab.label) },
                colors = itemColors,
                modifier = Modifier.testTag("nav_${tab.name.lowercase()}")
            )
        }
    }
}