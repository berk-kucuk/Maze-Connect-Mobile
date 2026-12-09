package com.mazeconnect.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.painterResource
import android.os.Build
import androidx.lifecycle.viewmodel.compose.viewModel
import com.mazeconnect.app.data.AppState
import com.mazeconnect.app.service.Link
import com.mazeconnect.app.ui.components.MazeLabel
import com.mazeconnect.app.ui.screens.AiChatScreen
import com.mazeconnect.app.ui.screens.CommandsScreen
import com.mazeconnect.app.ui.screens.DashboardScreen
import com.mazeconnect.app.ui.screens.GuardScreen
import com.mazeconnect.app.ui.screens.MediaScreen
import com.mazeconnect.app.ui.screens.RemoteScreen
import com.mazeconnect.app.ui.screens.SharedFolderScreen
import com.mazeconnect.app.ui.screens.MorePage
import com.mazeconnect.app.ui.screens.MoreScreen
import com.mazeconnect.app.ui.screens.SubpageHeader
import com.mazeconnect.app.ui.screens.DevicesScreen
import com.mazeconnect.app.ui.screens.PairingDialog
import com.mazeconnect.app.ui.screens.SettingsScreen
import com.mazeconnect.app.ui.screens.TransfersScreen
import com.mazeconnect.app.ui.screens.FileOfferDialog
import com.mazeconnect.app.ui.theme.LocalMazeColors
import com.mazeconnect.app.ui.theme.MazeColors
import com.mazeconnect.app.ui.theme.MazeConnectTheme
import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat

class MainActivity : ComponentActivity() {

    /**
     * Asking is not optional on Android 13 and later.
     *
     * POST_NOTIFICATIONS has been declared in the manifest all along, but a
     * manifest entry alone grants nothing from API 33: until the user is
     * actually asked, *every* notification this app posts is dropped
     * silently. That covered the foreground-service notification — the one
     * disclosure that the app is holding a link — and it would have covered
     * the pairing request too, which is the one notification the user must
     * see for the computer's Pair button to lead anywhere while the app is
     * backgrounded.
     *
     * Nothing is gated on the answer. A refusal costs the user the
     * notifications and nothing else; the link, the widgets and the pairing
     * dialog all work exactly as before, so there is no reason to ask twice
     * or to explain first.
     */
    private fun isGranted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    /**
     * Without ACCESS_LOCAL_NETWORK the phone is invisible on the LAN from
     * Android 17 on.
     *
     * Android 17 blocks local-network traffic for every app that targets
     * API 37 until the user grants ACCESS_LOCAL_NETWORK — a runtime
     * permission, so the manifest entry alone does nothing. This app has
     * targeted 37 from the start, so the day the phone took the Android 17
     * update the link went dark with no error anywhere: the beacon's sends
     * and receives were dropped, the listening socket could not be reached
     * from the computer, and the device list stayed empty while two
     * computers on the same network still found each other fine.
     *
     * Below API 37 the platform grants it implicitly with INTERNET, and the
     * docs say not to ask for it there.
     *
     * The sockets opened while access was blocked are rebound once it is
     * granted, so the list fills without restarting the app.
     */
    private fun hasLocalNetworkPermission(): Boolean =
        Build.VERSION.SDK_INT < LOCAL_NETWORK_SDK ||
            isGranted(Manifest.permission.ACCESS_LOCAL_NETWORK)

    /** Whether the last check found local-network access missing. */
    private var localNetworkBlocked = false

    /**
     * One launcher for both prompts. Two separate launches in a row lose the
     * second: the platform shows one permission request at a time and the
     * other is answered as denied without ever being shown.
     */
    private val permissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            if (Build.VERSION.SDK_INT >= LOCAL_NETWORK_SDK &&
                result[Manifest.permission.ACCESS_LOCAL_NETWORK] == true
            ) {
                localNetworkBlocked = false
                Link.manager(this).rescan()
            }
        }

    private fun requestPermissionsIfNeeded() {
        val missing = buildList {
            if (!hasLocalNetworkPermission()) {
                localNetworkBlocked = true
                add(Manifest.permission.ACCESS_LOCAL_NETWORK)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                !isGranted(Manifest.permission.POST_NOTIFICATIONS)
            ) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (missing.isNotEmpty()) permissions.launch(missing.toTypedArray())
    }

    override fun onResume() {
        super.onResume()
        // Granted from Settings (after the dialog was declined for good)
        // while the app was in the background: rebind now, not at the next
        // network change.
        if (localNetworkBlocked && hasLocalNetworkPermission()) {
            localNetworkBlocked = false
            Link.manager(this).rescan()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        requestPermissionsIfNeeded()

        // Tapping a widget configured for a particular computer should open
        // straight onto that computer's data, not whichever one the
        // in-app switcher last had selected.
        val openDeviceId = intent?.getStringExtra(EXTRA_OPEN_DEVICE_ID)
        // A launcher shortcut names a tab. Looked up in a fixed table: this
        // activity is exported, and a name from outside only ever chooses
        // which page is shown first.
        val requested = intent?.getStringExtra(EXTRA_OPEN_TAB)
        val openTab = when (requested) {
            "media" -> TAB_MEDIA
            "remote" -> TAB_REMOTE
            "commands" -> TAB_MORE
            "files" -> TAB_FILES
            else -> TAB_HOME
        }
        val openMore = if (requested == "commands") MorePage.COMMANDS.name else null

        setContent {
            // A ViewModel, not a remembered object: the link must survive a
            // configuration change rather than being torn down and rebuilt
            // every time the screen rotates.
            val state: AppState = viewModel()

            androidx.compose.runtime.LaunchedEffect(openDeviceId) {
                openDeviceId?.let(state::selectDevice)
            }

            MazeConnectTheme {
                MazeConnectApp(state, openTab, openMore)
            }
        }
    }

    /** Volume keys turn slides while the presenter is on screen. */
    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent): Boolean {
        val handler = com.mazeconnect.app.ui.screens.VolumeKeyRouter.handler
        if (handler != null && isVolumeKey(keyCode)) {
            if (event.repeatCount == 0) handler(keyCode == android.view.KeyEvent.KEYCODE_VOLUME_UP)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: android.view.KeyEvent): Boolean {
        if (com.mazeconnect.app.ui.screens.VolumeKeyRouter.handler != null && isVolumeKey(keyCode)) {
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    private fun isVolumeKey(keyCode: Int) =
        keyCode == android.view.KeyEvent.KEYCODE_VOLUME_UP ||
            keyCode == android.view.KeyEvent.KEYCODE_VOLUME_DOWN

    /** The one moment Android lets this app read the clipboard: its window
     *  has focus. Sync sends from here (see ClipboardBridge). */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            com.mazeconnect.app.service.ClipboardBridge.sendIfChanged(
                this, com.mazeconnect.app.service.MazeConnectService.manager(),
            )
        }
    }

    companion object {
        const val EXTRA_OPEN_DEVICE_ID = "openDeviceId"
        const val EXTRA_OPEN_TAB = "openTab"

        /** Android 17, where ACCESS_LOCAL_NETWORK became a runtime permission. */
        private const val LOCAL_NETWORK_SDK = 37
    }
}

@Composable
private fun MazeConnectApp(
    state: AppState,
    initialTab: Int = TAB_HOME,
    initialMorePage: String? = null,
) {
    val devices by state.devices.collectAsState()
    val selectedDeviceId by state.selectedDeviceId.collectAsState()
    val pairing by state.pendingPairing.collectAsState()
    val update by state.update.collectAsState()
    // Mirrored into composition state because the preference itself is a
    // plain SharedPreferences read, which recomposition cannot observe.
    var updateCheckEnabled by remember { mutableStateOf(state.updateCheckEnabled) }
    var liveStatusEnabled by remember { mutableStateOf(state.liveStatusEnabled) }
    val status by state.status.collectAsState()
    val fingerprint by state.fingerprint.collectAsState()
    val systemStatus by state.systemStatus.collectAsState()
    val commands by state.commands.collectAsState()
    val ai by state.ai.collectAsState()
    val guard by state.guard.collectAsState()
    val media by state.media.collectAsState()
    val fileOffer by state.fileOffer.collectAsState()
    val fileOffers by state.fileOffers.collectAsState()
    val transfers by state.transfers.collectAsState()

    // Five fixed destinations; the rest live under More. See MoreScreen for
    // why the bar no longer carries every page.
    var tab by rememberSaveable { mutableIntStateOf(initialTab) }
    var morePageName by rememberSaveable { mutableStateOf(initialMorePage) }
    var filesOnComputer by rememberSaveable { mutableStateOf(false) }
    val inputState by state.inputState.collectAsState()
    val sharedFolder by state.sharedFolder.collectAsState()
    val previews by state.previews.collectAsState()
    val folderDownloads by state.folderDownloads.collectAsState()
    var clipboardSync by remember { mutableStateOf(state.clipboardSyncEnabled) }
    val morePage = morePageName?.let { name -> MorePage.entries.firstOrNull { it.name == name } }
    val colors = LocalMazeColors.current
    var shareStatus by remember { mutableStateOf(state.shareStatusEnabled) }
    var allowRing by remember { mutableStateOf(state.allowRingEnabled) }
    var allowLock by remember { mutableStateOf(state.allowLockEnabled) }
    val approvalKeyCode by state.approvalKeyCode.collectAsState()
    val context = androidx.compose.ui.platform.LocalContext.current

    fun openMore(page: MorePage?) {
        tab = TAB_MORE
        morePageName = page?.name
    }

    // Back walks up, the way every Android app does: a page under More back
    // to More, any other tab back to Home, and only Home leaves the app.
    BackHandler(enabled = tab == TAB_MORE && morePage != null) { morePageName = null }
    BackHandler(enabled = tab != TAB_HOME && !(tab == TAB_MORE && morePage != null)) {
        tab = TAB_HOME
    }

    // Read from the inset rather than a callback: it follows the keyboard's
    // animation, so the chrome leaves as the keyboard arrives instead of
    // snapping out a frame later.
    val imeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0

    androidx.compose.runtime.LaunchedEffect(Unit) {
        state.start(Build.MODEL ?: "Android device")
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        // enableEdgeToEdge() draws behind the system bars, so the insets
        // have to be consumed here. Without this the masthead sits under
        // the status bar: it collides with the clock, and the tab targets
        // are partly unreachable because the system bar takes the touches.
        //
        // One padding, from the **union** of the bars, the cutout and the IME.
        // Both previous attempts got this wrong in opposite directions, and
        // each mistake is easy to make again:
        //
        //  * safeDrawing *plus* imePadding subtracted the keyboard twice, and
        //    the content jumped up by two keyboard heights.
        //  * Dropping the IME entirely and leaving it to `adjustResize` did
        //    nothing at all: under enableEdgeToEdge the window no longer fits
        //    the system windows, so adjustResize never shrinks it and the
        //    input box sat behind the keyboard.
        //
        // safeDrawing already folds the IME in with the bars — its bottom is
        // the *larger* of the navigation bar and the keyboard, not their sum —
        // so it is one modifier and it cannot double-count. Do not add
        // imePadding() anywhere beneath this.
        Column(
            Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
        ) {
            // While the keyboard is up the column has perhaps a third of its
            // usual height, and the chrome would eat most of it — leaving the
            // transcript a sliver. The masthead is decoration, and the nav is
            // behind the keyboard anyway, so neither is worth the room.
            if (!imeVisible) Masthead(
                devices = devices,
                selectedDeviceId = selectedDeviceId,
                onSelectDevice = state::selectDevice,
                onOpenDevices = { openMore(MorePage.DEVICES) },
            )

            Box(Modifier.weight(1f)) {
                when (tab) {
                    TAB_HOME -> DashboardScreen(
                        devices = devices,
                        selectedDeviceId = selectedDeviceId,
                        state = systemStatus,
                        onRefresh = state::refreshSystemStatus,
                        onManualRefresh = state::refreshDashboard,
                        onOpenDevices = { openMore(MorePage.DEVICES) },
                        canUnlock = state::canUnlock,
                        onUnlock = { id ->
                            context.startActivity(
                                com.mazeconnect.app.security.ApprovalActivity.unlockIntent(context, id)
                            )
                        },
                    )
                    TAB_MEDIA -> MediaScreen(
                        devices = devices,
                        selectedDeviceId = selectedDeviceId,
                        state = media,
                        onWatch = state::watchMedia,
                        onCommand = state::mediaCommand,
                    )
                    TAB_REMOTE -> RemoteScreen(
                        devices = devices,
                        selectedDeviceId = selectedDeviceId,
                        state = inputState,
                        onStart = state::startInput,
                        onStop = state::stopInput,
                        onEvent = state::sendInput,
                    )
                    TAB_FILES -> Column(Modifier.fillMaxSize()) {
                        // Two places files live: here, and the one folder the
                        // computer shares.
                        Row(
                            Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 12.dp),
                            horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp),
                        ) {
                            com.mazeconnect.app.ui.components.MazeButton(
                                "Transfers", { filesOnComputer = false },
                                primary = !filesOnComputer, modifier = Modifier.weight(1f),
                            )
                            com.mazeconnect.app.ui.components.MazeButton(
                                "Computer's folder", { filesOnComputer = true },
                                primary = filesOnComputer, modifier = Modifier.weight(1f),
                            )
                        }
                        Box(Modifier.weight(1f)) {
                            if (filesOnComputer) {
                                SharedFolderScreen(
                                    devices = devices,
                                    selectedDeviceId = selectedDeviceId,
                                    state = sharedFolder,
                                    onList = state::listFolder,
                                    onFetch = state::fetchFromFolder,
                                    previews = previews,
                                    onPreview = state::requestPreview,
                                    downloads = folderDownloads,
                                    transfers = transfers,
                                    onForgetDownload = state::forgetDownload,
                                )
                            } else {
                                TransfersScreen(
                                    transfers = transfers,
                                    inboxPath = state.inboxPath,
                                    onClearFinished = state::clearFinishedTransfers,
                                    onSendFile = state::sendFile,
                                    onSendText = state::sendText,
                                    onSendFiles = state::sendFiles,
                                    onSendFolder = state::sendFolder,
                                    onCancel = state::cancelTransfer,
                                )
                            }
                        }
                    }
                    else -> if (morePage == null) {
                        MoreScreen(
                            pairedCount = devices.count { it.paired },
                            connectedCount = devices.count { it.paired && it.connected },
                            installedVersion = state.installedVersionName,
                            onOpen = { openMore(it) },
                        )
                    } else {
                        Column(Modifier.fillMaxSize()) {
                            if (!imeVisible) SubpageHeader(morePage) { morePageName = null }
                            Box(Modifier.weight(1f)) {
                                MorePageContent(
                                    page = morePage,
                                    state = state,
                                    devices = devices,
                                    selectedDeviceId = selectedDeviceId,
                                    ai = ai,
                                    guard = guard,
                                    fingerprint = fingerprint,
                                    update = update,
                                    updateCheckEnabled = updateCheckEnabled,
                                    onSetUpdateCheckEnabled = {
                                        state.updateCheckEnabled = it
                                        updateCheckEnabled = it
                                    },
                                    liveStatusEnabled = liveStatusEnabled,
                                    onSetLiveStatusEnabled = {
                                        state.liveStatusEnabled = it
                                        liveStatusEnabled = it
                                    },
                                    shareStatus = shareStatus,
                                    onSetShareStatus = {
                                        state.shareStatusEnabled = it
                                        shareStatus = it
                                    },
                                    allowRing = allowRing,
                                    onSetAllowRing = {
                                        state.allowRingEnabled = it
                                        allowRing = it
                                    },
                                    clipboardSync = clipboardSync,
                                    onSetClipboardSync = {
                                        state.clipboardSyncEnabled = it
                                        clipboardSync = it
                                    },
                                    commands = commands,
                                    approvalKeyCode = approvalKeyCode,
                                    allowLock = allowLock,
                                    onSetAllowLock = {
                                        state.allowLockEnabled = it
                                        allowLock = it
                                    },
                                )
                            }
                        }
                    }
                }
            }

            if (status.isNotEmpty() && !imeVisible) {
                Box(Modifier.fillMaxWidth().height(1.dp).background(colors.hairline))
                Text(
                    text = status,
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.dim,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
                )
            }

            if (!imeVisible) BottomNav(
                items = listOf("Home", "Media", "Remote", "Files", "More"),
                selected = tab,
                onSelect = { chosen ->
                    // Tapping More again while on one of its pages goes back
                    // to the list, as a bar item that is already selected does
                    // in every other app.
                    if (chosen == TAB_MORE && tab == TAB_MORE) morePageName = null
                    tab = chosen
                },
            )
        }
    }

    // Only prompt once the code is actually derived: the pending pairing is
    // created before the peer's nonce arrives, and showing an empty readout
    // would invite the user to "confirm" nothing.
    fileOffer?.let { offer ->
        // The oldest waiting offer, with the rest of its batch: one answer
        // for a whole batch, and the count of what else is waiting.
        val batch = if (offer.batchId == null) listOf(offer) else
            fileOffers.filter { it.deviceId == offer.deviceId && it.batchId == offer.batchId }
        FileOfferDialog(
            offer = offer,
            batch = batch,
            othersWaiting = fileOffers.size - batch.size,
            onAccept = { state.respondToFileOffer(true) },
            onDecline = { state.respondToFileOffer(false) },
            onAcceptAll = { state.respondToAllOffers(true) },
            onAlwaysAccept = {
                state.setAutoAcceptFiles(offer.deviceId, true)
                state.respondToFileOffer(true)
            },
        )
    }

    pairing?.takeIf { it.verificationCode.isNotEmpty() }?.let {
        PairingDialog(
            deviceName = it.deviceName,
            weInitiated = it.weInitiated,
            verificationCode = it.verificationCode,
            answered = it.localAccepted,
            onAccept = { state.respondToPairing(true) },
            onReject = { state.respondToPairing(false) },
        )
    }
}

@Composable
private fun Masthead(
    devices: List<com.mazeconnect.app.data.DeviceRow> = emptyList(),
    selectedDeviceId: String? = null,
    onSelectDevice: (String) -> Unit = {},
    onOpenDevices: () -> Unit = {},
) {
    val colors = LocalMazeColors.current
    val reachable = devices.filter { it.paired && it.connected }

    Column {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 18.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "MAZE",
                style = MaterialTheme.typography.labelMedium,
                color = MazeColors.Paper,
            )
            Spacer(Modifier.width(10.dp))
            Box(Modifier.width(1.dp).height(14.dp).background(colors.hairline))
            Spacer(Modifier.width(10.dp))
            Text(
                text = "CONNECT",
                style = MaterialTheme.typography.labelMedium,
                color = colors.dim,
            )
            Spacer(Modifier.weight(1f))
            // Which computer this is talking to, always in view — the one
            // question every other screen depends on. A tap goes to Devices,
            // where a missing link is fixed.
            val current = reachable.firstOrNull { it.deviceId == selectedDeviceId }
                ?: reachable.firstOrNull()
            val paired = devices.any { it.paired }
            Row(
                Modifier.clickable(onClick = onOpenDevices).padding(start = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                com.mazeconnect.app.ui.components.StatusGlyph(active = current != null)
                Spacer(Modifier.width(8.dp))
                Text(
                    text = when {
                        current != null -> current.name
                        paired -> "Not reachable"
                        else -> "Not paired"
                    }.uppercase(),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (current != null) MazeColors.Paper else colors.dim,
                    maxLines = 1,
                )
            }
        }
        // Only shown once there is something to switch between — the common
        // single-computer case looks exactly as it always has.
        if (reachable.size > 1) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 0.dp)
                    .padding(bottom = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                reachable.forEachIndexed { index, device ->
                    if (index > 0) Spacer(Modifier.width(8.dp))
                    val active = device.deviceId == selectedDeviceId
                    Box(
                        Modifier
                            .clickable { onSelectDevice(device.deviceId) }
                            .background(if (active) colors.dim.copy(alpha = 0.16f) else Color.Transparent)
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Text(
                            text = device.name,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (active) MazeColors.Paper else colors.dim,
                        )
                    }
                }
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(colors.hairline))
    }
}

/**
 * Navigation along the bottom.
 *
 * It started as tabs in the masthead, which held for two and broke for three
 * — "SETTINGS" wrapped on a 1080px screen. More to the point, the top of a
 * phone is the part of the screen a thumb cannot reach, and this app is now
 * something you open to *do* things rather than to read one page.
 *
 * The active item is marked by a rule above it and by weight, not by colour:
 * the palette has no accent, and an indicator that depended on hue would say
 * nothing on a monochrome surface.
 */
@Composable
private fun BottomNav(items: List<String>, selected: Int, onSelect: (Int) -> Unit) {
    val colors = LocalMazeColors.current

    // Parallel to `items` by position.
    val icons = listOf(
        R.drawable.ic_home,
        R.drawable.ic_media,
        R.drawable.ic_remote,
        R.drawable.ic_files,
        R.drawable.ic_more,
    )

    Column {
        Box(Modifier.fillMaxWidth().height(1.dp).background(colors.hairline))
        // Five equal columns, never scrolling. The bar used to hold eight
        // pages and scroll sideways, so half of them were off screen and the
        // bar itself was something to learn; the rest now live under More.
        Row(Modifier.fillMaxWidth()) {
            items.forEachIndexed { index, title ->
                val active = selected == index
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .weight(1f)
                        .clickable(indication = null, interactionSource = null) {
                            onSelect(index)
                        }
                        .padding(bottom = 12.dp),
                ) {
                    // The active item is marked by a rule and by weight, not
                    // colour: the palette has no accent.
                    Box(
                        Modifier
                            .fillMaxWidth(0.6f)
                            .height(2.dp)
                            .background(if (active) MazeColors.Paper else Color.Transparent),
                    )
                    Spacer(Modifier.height(10.dp))
                    icons.getOrNull(index)?.let { icon ->
                        Icon(
                            painter = painterResource(icon),
                            contentDescription = null,
                            tint = if (active) MazeColors.Paper else colors.dim,
                            modifier = Modifier.size(20.dp),
                        )
                        Spacer(Modifier.height(5.dp))
                    }
                    MazeLabel(
                        title,
                        color = if (active) MazeColors.Paper else colors.dim,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

/** One page opened from More. Kept out of the main `when` so the tab body
 *  stays readable. */
@Composable
private fun MorePageContent(
    page: MorePage,
    state: AppState,
    devices: List<com.mazeconnect.app.data.DeviceRow>,
    selectedDeviceId: String?,
    ai: com.mazeconnect.core.AiState?,
    guard: com.mazeconnect.core.GuardStateSnapshot?,
    fingerprint: String,
    update: com.mazeconnect.app.update.UpdateStatus,
    updateCheckEnabled: Boolean,
    onSetUpdateCheckEnabled: (Boolean) -> Unit,
    liveStatusEnabled: Boolean,
    onSetLiveStatusEnabled: (Boolean) -> Unit,
    shareStatus: Boolean,
    onSetShareStatus: (Boolean) -> Unit,
    allowRing: Boolean,
    onSetAllowRing: (Boolean) -> Unit,
    clipboardSync: Boolean,
    onSetClipboardSync: (Boolean) -> Unit,
    commands: com.mazeconnect.core.CommandsState?,
    approvalKeyCode: String?,
    allowLock: Boolean,
    onSetAllowLock: (Boolean) -> Unit,
) {
    when (page) {
        MorePage.COMMANDS -> CommandsScreen(
            devices = devices,
            selectedDeviceId = selectedDeviceId,
            state = commands,
            onRefresh = state::refreshCommands,
            onRun = state::runCommand,
        )
        MorePage.DEVICES -> DevicesScreen(
            devices = devices,
            displayFingerprint = state::displayFingerprint,
            onPair = state::requestPairing,
            onUnpair = state::unpair,
            onReconnect = state::reconnect,
            onPairByAddress = state::requestPairingAtAddress,
            onScan = state::rescan,
            onAutoAccept = state::setAutoAcceptFiles,
        )
        MorePage.GUARD -> GuardScreen(
            devices = devices,
            selectedDeviceId = selectedDeviceId,
            state = guard,
            onRefresh = state::refreshGuard,
            onSet = state::setGuardKill,
        )
        MorePage.AI -> AiChatScreen(
            devices = devices,
            selectedDeviceId = selectedDeviceId,
            state = ai,
            onRefreshModels = state::refreshAiModels,
            onSend = state::sendAiPrompt,
            onPickModel = state::pickAiModel,
            onClear = state::clearAiTranscript,
        )
        MorePage.SETTINGS -> SettingsScreen(
            fingerprint = fingerprint,
            displayFingerprint = state::displayFingerprint,
            installedVersion = state.installedVersionName,
            liveStatusSupported = state.liveStatusSupported,
            liveStatusEnabled = liveStatusEnabled,
            liveStatusPromotion = state::liveStatusPromotion,
            onSetLiveStatusEnabled = onSetLiveStatusEnabled,
            update = update,
            updateCheckEnabled = updateCheckEnabled,
            onSetUpdateCheckEnabled = onSetUpdateCheckEnabled,
            onCheckForUpdate = state::checkForUpdateNow,
            updateCheckAvailable = state.updateCheckAvailable,
            shareStatus = shareStatus,
            onSetShareStatus = onSetShareStatus,
            allowRing = allowRing,
            onSetAllowRing = onSetAllowRing,
            onTestRing = state::testRing,
            clipboardSync = clipboardSync,
            onSetClipboardSync = onSetClipboardSync,
            approvalKeyCode = approvalKeyCode,
            onSetUpApprovals = state::setUpApprovals,
            onRemoveApprovals = state::removeApprovals,
            allowLock = allowLock,
            onSetAllowLock = onSetAllowLock,
        )
    }
}

private const val TAB_HOME = 0
private const val TAB_MEDIA = 1
private const val TAB_REMOTE = 2
private const val TAB_FILES = 3
private const val TAB_MORE = 4
