package com.mazeconnect.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.IBinder
import android.util.Log
import android.util.Patterns
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.mazeconnect.app.MainActivity
import com.mazeconnect.app.R
import com.mazeconnect.app.security.ApprovalActivity
import com.mazeconnect.core.approval.ApprovalPurpose
import com.mazeconnect.core.DeviceEvent
import com.mazeconnect.core.DeviceManager
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.launch

/**
 * Keeps the LAN link alive while the app is in the background.
 *
 * A foreground service with a visible notification, not a background one:
 * an app holding a network link to another device should be something the
 * user can see and stop, not something running invisibly. The notification
 * is the honest disclosure of that, so it is deliberately not made
 * minimum-priority to hide it.
 */
class MazeConnectService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    /** Only for watchOpenOnPhone()'s collection — the service itself has no
     *  built-in coroutine scope the way a ViewModel does. */
    private var serviceScope: CoroutineScope? = null
    private var eventsJob: Job? = null
    private var liveStatusJob: Job? = null
    private var transfersJob: Job? = null
    private var mediaNotification: MediaNotification? = null

    /**
     * The notifications, the ringer and the media session all run on
     * [serviceScope] with nobody looking. Without a handler one unexpected
     * throw from any of them — a notification the system refuses, a media
     * session already released — went to the thread's default handler,
     * which on Android is the process dying in the background. Same
     * backstop as the link's own scope in [Link].
     */
    private val crashGuard = CoroutineExceptionHandler { _, throwable ->
        Log.e(TAG, "uncaught failure in the service scope", throwable)
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        createOpenOnPhoneChannel()
        createPairingChannel()
        createApprovalChannel()
        createTransfersChannel()
        acquireWifiLocks()
        watchNetwork()
    }

    /**
     * The system's "your time is up" for a timed foreground-service type.
     *
     * `connectedDevice` carries no timeout today, so this should never fire —
     * it is here because the previous `dataSync` type did carry one (six
     * hours in any 24 from Android 15), no override existed, and the platform
     * answers that silence by killing the process. That is precisely what a
     * user sees as the app crashing by itself in the background.
     *
     * If a future platform does put a clock on this type, the contract is to
     * stop promptly: the few seconds of grace are not enough to negotiate
     * anything, and an orderly stop the user can restart beats a kill they
     * cannot explain. Both arities are overridden because API 35 calls the
     * one-argument form and API 36+ the two-argument one.
     */
    override fun onTimeout(startId: Int) {
        stopBecauseOfTimeout()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        stopBecauseOfTimeout()
    }

    private fun stopBecauseOfTimeout() {
        Log.w(TAG, "foreground service timed out; stopping the link")
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        // The service being destroyed is the user actually stopping the link,
        // so this is where the manager goes down — not when a screen closes.
        Link.shutdown()
        attachManager(null)
        runCatching { multicastLock?.release() }
        runCatching { wifiLock?.release() }
        multicastLock = null
        wifiLock = null
        networkCallback?.let {
            runCatching {
                (getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager)
                    .unregisterNetworkCallback(it)
            }
        }
        networkCallback = null
        LiveStatusNotification.clear(this)
        mediaNotification?.stop()
        mediaNotification = null
        serviceScope?.cancel()
        serviceScope = null
        eventsJob = null
        liveStatusJob = null
        transfersJob = null
        getSystemService(NotificationManager::class.java).apply {
            cancel(TRANSFER_NOTIFICATION_ID)
            cancel(OFFER_NOTIFICATION_ID)
        }
        super.onDestroy()
    }

    /**
     * Reconnect the moment the network comes back.
     *
     * The link does not survive Wi-Fi dropping, and the manager's own sweep
     * would eventually notice — but "eventually" is up to ten seconds, and
     * that is exactly the window in which someone picks the phone up to check
     * whether it reconnected. Finding a blank dashboard there is what makes
     * the app feel unreliable even when it is about to recover on its own.
     *
     * onAvailable also fires for a *different* network (Wi-Fi to mobile data,
     * or a new access point), which is when the multicast socket's binding
     * has gone stale and needs rebinding — see Beacon.refresh().
     */
    private fun watchNetwork() {
        val manager = runCatching {
            getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        }.getOrNull() ?: return

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                sharedManager?.onNetworkAvailable()
            }
        }
        // Only networks that actually carry traffic; a captive-portal or
        // no-internet transport would just make us dial into nothing.
        // Deliberately **not** filtered on NET_CAPABILITY_INTERNET. This is a
        // LAN application: the network that matters is the one the computer is
        // on, and a Wi-Fi network with no route to the internet — an isolated
        // router, a hotspot, a captive portal not yet signed into — is one this
        // app should work on. Requiring INTERNET meant not being told about
        // exactly those.
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .build()
        runCatching { manager.registerNetworkCallback(request, callback) }
            .onSuccess { networkCallback = callback }
    }

    /**
     * Discovery is multicast, and Android drops multicast frames before they
     * reach an app unless a lock is held — so without this the phone can miss
     * the computer's announcements entirely. The Wi-Fi lock is the other half:
     * it stops the radio being parked while the screen is off, which is exactly
     * when a widget tap needs the link to still be there.
     */
    private fun acquireWifiLocks() {
        val wifi = runCatching {
            applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        }.getOrNull() ?: return

        runCatching {
            wifi.createMulticastLock("maze-connect").apply {
                setReferenceCounted(false)
                acquire()
            }
        }.onSuccess { multicastLock = it }

        runCatching {
            wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "maze-connect").apply {
                setReferenceCounted(false)
                acquire()
            }
        }.onSuccess { wifiLock = it }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // The type is stated here as well as in the manifest. On API 29+ the
        // two-argument overload takes whatever the manifest declared, which
        // works but leaves the caller silent about it; saying it out loud is
        // what makes a later manifest edit a compile-time concern rather than
        // a runtime surprise.
        //
        // Guarded, because it can be refused, and an unguarded refusal kills
        // the process. The case that bit: the system reclaims the process
        // while the app is in the background, then honours START_STICKY by
        // restarting the service with a null intent. From Android 12 that
        // restart carries no exemption from the background-start rule, so
        // startForeground() throws ForegroundServiceStartNotAllowedException
        // — "Maze Connect keeps stopping" with nobody touching the phone. A
        // service that may not be foreground has nothing to do here, so it
        // stops cleanly and the next app launch brings the link back.
        val foreground = runCatching {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
        }
        if (foreground.isFailure) {
            Log.w(TAG, "not allowed to run in the foreground; stopping", foreground.exceptionOrNull())
            stopSelf(startId)
            return START_NOT_STICKY
        }
        // The Live Update's Refresh button lands here. Asking costs one small
        // message on an already-open link, and it is the difference between a
        // reading the user waits a minute for and one they can pull now.
        if (intent?.action == ACTION_REFRESH_STATUS) {
            // The answer arrives back through the throttled collector below,
            // so it has to be let through or the button swallows its own
            // result.
            LiveStatusNotification.forceNextUpdate()
            sharedManager?.let { manager ->
                manager.connectedIds.value.forEach { manager.requestStatus(it) }
            }
        }
        // Bring the link up from here too. A widget tap starts this service
        // with no Activity involved, and the link has to exist before the tap
        // can do anything with it.
        if (Link.ensureStarted(applicationContext)) {
            val manager = Link.manager(applicationContext)
            attachManager(manager)
            watchOpenOnPhone(manager)
            watchLiveStatus(manager)
            watchMedia(manager)
            watchTransfers(manager)
        }
        // START_STICKY: if the system reclaims us under pressure, the link
        // should come back rather than silently staying down.
        return START_STICKY
    }

    /**
     * Post a notification whenever the computer pushes something to open.
     *
     * Not opened directly: this runs while backgrounded as often as not,
     * and Android refuses to start an Activity from a background/service
     * context in that case — a direct startActivity() here would frequently
     * just silently fail. A notification tap is exempt from that
     * restriction, so the arrival posts one and the *tap* is what acts.
     *
     * Guarded against being wired up twice: onStartCommand() can run more
     * than once per process (a widget tap, a second launch) and this must
     * not end up collecting the same flow twice, doubling every notification.
     */
    private fun watchOpenOnPhone(manager: DeviceManager) {
        if (eventsJob != null) return
        val scope = serviceScope
            ?: CoroutineScope(SupervisorJob() + Dispatchers.Main + crashGuard)
                .also { serviceScope = it }
        eventsJob = scope.launch {
            manager.events.collect { event ->
                when (event) {
                    is DeviceEvent.OpenOnPhone -> postOpenOnPhoneNotification(event.text)
                    is DeviceEvent.PairingRequested ->
                        postPairingNotification(event.deviceName)
                    is DeviceEvent.ClipboardReceived ->
                        ClipboardBridge.receive(this@MazeConnectService, event.text)
                    is DeviceEvent.FindPhone ->
                        if (event.ring) {
                            FindPhoneRinger.start(this@MazeConnectService, event.deviceName)
                        } else {
                            FindPhoneRinger.stop(this@MazeConnectService)
                        }
                    // A pairing that ended, either way, retires its
                    // notification: leaving it up invites a tap that opens
                    // an app with no dialog in it.
                    is DeviceEvent.PairingCompleted, is DeviceEvent.PairingFailed ->
                        getSystemService(NotificationManager::class.java)
                            .cancel(PAIRING_NOTIFICATION_ID)
                    // An unlock is asked for from the app's own screen, which
                    // is already showing it; administrator approval arrives on
                    // its own and needs raising.
                    is DeviceEvent.ApprovalRequested ->
                        if (event.prompt.purpose != ApprovalPurpose.UNLOCK) {
                            postApprovalNotification(event.prompt.computerName)
                        }
                    is DeviceEvent.ApprovalClosed ->
                        getSystemService(NotificationManager::class.java)
                            .cancel(APPROVAL_NOTIFICATION_ID)
                    is DeviceEvent.PhoneLocked -> postLockedNotification(event.deviceName)
                    else -> {}
                }
            }
        }
    }

    /**
     * Keep the Live Update in step with the computer's readings.
     *
     * Driven from the service rather than a screen, and that is the point:
     * the reading is for the status bar and the lock screen, which are
     * exactly the places a person looks *instead of* opening the app. The
     * manager's background sweep already asks every connected computer for a
     * snapshot on a slow timer for the widgets' sake, so this costs no extra
     * traffic — it consumes what is already arriving.
     *
     * With more than one computer connected it follows the freshest reading
     * rather than publishing one notification per machine. Two permanent
     * entries in the shade for what a person thinks of as "my computer" is
     * worse than one that occasionally switches, and the title names which
     * machine it is showing.
     */
    private fun watchLiveStatus(manager: DeviceManager) {
        if (!LiveStatusNotification.isSupported()) return
        if (liveStatusJob != null) return
        val scope = serviceScope ?: return
        liveStatusJob = scope.launch {
            manager.systemStatus.collect { byDevice ->
                LiveStatusNotification.refresh(this@MazeConnectService, byDevice) { deviceId ->
                    manager.pairedDevices.value
                        .firstOrNull { it.deviceId == deviceId }?.deviceName
                }
            }
        }
    }

    /**
     * The computer's now-playing as a phone media control — lock screen,
     * quick settings, a paired watch. Owned by the service because those are
     * exactly the places someone looks without opening the app.
     */
    private fun watchMedia(manager: DeviceManager) {
        if (mediaNotification != null) return
        val scope = serviceScope ?: return
        mediaNotification = MediaNotification(this, manager).also { it.start(scope) }
    }

    private fun postOpenOnPhoneNotification(text: String) {
        val manager = getSystemService(NotificationManager::class.java)
        val link = webLink(text)
        val isUrl = link != null

        val tap = if (isUrl) {
            // An Activity start from a notification tap — the one context
            // this restriction does not apply to.
            PendingIntent.getActivity(
                this, 0,
                Intent(Intent.ACTION_VIEW, link).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        } else {
            // A broadcast rather than an activity: nothing to view, just
            // text to put on the clipboard, and a broadcast carries no
            // background-start restriction to begin with.
            PendingIntent.getBroadcast(
                this, 0,
                Intent(this, OpenOnPhoneReceiver::class.java)
                    .putExtra(OpenOnPhoneReceiver.EXTRA_TEXT, text),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        val notification = NotificationCompat.Builder(this, OPEN_CHANNEL_ID)
            .setContentTitle(getString(R.string.open_on_phone_notification_title))
            .setContentText(
                if (link != null) link.toString() else getString(R.string.open_on_phone_notification_text),
            )
            .setSmallIcon(android.R.drawable.ic_menu_send)
            .setAutoCancel(true)
            .setContentIntent(tap)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        manager.notify(OPEN_NOTIFICATION_ID, notification)
    }

    /**
     * An http(s) link to open, or null for anything that should only be
     * copied.
     *
     * Patterns.WEB_URL alone was the test before, and it is far looser than
     * "safe to hand to ACTION_VIEW": it matches bare hosts ("example.com"),
     * which Uri.parse turns into a scheme-less Uri no browser will take — so
     * the tap silently did nothing. Scheme-less links now get https, and
     * anything with another scheme (intent:, file:, content:, javascript:) is
     * never opened, only copied.
     */
    private fun webLink(text: String): Uri? {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() }) return null
        if (!Patterns.WEB_URL.matcher(trimmed).matches()) return null
        val withScheme = if (trimmed.contains("://")) trimmed else "https://$trimmed"
        val uri = runCatching { Uri.parse(withScheme) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (uri.host.isNullOrEmpty()) return null
        return uri
    }

    /**
     * Tell the user a computer is asking to pair.
     *
     * The verification dialog is an Activity, so a request arriving with the
     * app backgrounded or the phone locked used to produce nothing at all on
     * this end while the computer sat waiting — which reads, correctly, as
     * "the phone is not responding".
     *
     * HIGH importance, unlike the other two channels here: this is a
     * time-limited security decision the user has to make, and one they did
     * not ask for at this moment. It is also the only notification in the
     * app that is worth interrupting for.
     *
     * The code itself is deliberately not in the notification — comparing a
     * SAS from the shade is comparing it without the context that gives it
     * meaning. The tap opens the app and the comparison happens there.
     */
    private fun postPairingNotification(deviceName: String) {
        val tap = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(this, PAIRING_CHANNEL_ID)
            .setContentTitle(getString(R.string.pairing_notification_title))
            .setContentText(getString(R.string.pairing_notification_text, deviceName))
            .setSmallIcon(R.drawable.ic_notification)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setContentIntent(tap)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        getSystemService(NotificationManager::class.java)
            .notify(PAIRING_NOTIFICATION_ID, notification)
    }

    /**
     * A computer wants administrator approval. HIGH importance like pairing:
     * someone is waiting at a terminal. The tap opens the approval screen —
     * the decision, the code and the fingerprint all happen there, never in
     * the shade.
     */
    private fun postApprovalNotification(computerName: String) {
        val tap = PendingIntent.getActivity(
            this,
            2,
            ApprovalActivity.intent(this),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(this, APPROVAL_CHANNEL_ID)
            .setContentTitle(getString(R.string.approval_notification_title, computerName))
            .setContentText(getString(R.string.approval_notification_text))
            .setSmallIcon(R.drawable.ic_notification)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setContentIntent(tap)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setTimeoutAfter(com.mazeconnect.core.Limits.APPROVAL_TIMEOUT_MS)
            .build()
        getSystemService(NotificationManager::class.java)
            .notify(APPROVAL_NOTIFICATION_ID, notification)
    }

    /** Said after the fact, so the owner knows which computer did it. */
    private fun postLockedNotification(computerName: String) {
        val notification = NotificationCompat.Builder(this, OPEN_CHANNEL_ID)
            .setContentTitle(getString(R.string.locked_notification_title, computerName))
            .setContentText(getString(R.string.locked_notification_text))
            .setSmallIcon(R.drawable.ic_notification)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        getSystemService(NotificationManager::class.java)
            .notify(LOCKED_NOTIFICATION_ID, notification)
    }

    private fun createApprovalChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            APPROVAL_CHANNEL_ID,
            getString(R.string.approval_channel_name),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = getString(R.string.approval_channel_description)
        }
        manager.createNotificationChannel(channel)
    }

    /**
     * Files moving, and files waiting for an answer, in the shade — so a
     * batch sent from the computer while the phone is in a pocket is seen,
     * and a long send can be followed without keeping the app open.
     *
     * One notification for all of it, updated at most twice a second.
     */
    @OptIn(kotlinx.coroutines.FlowPreview::class)
    private fun watchTransfers(manager: DeviceManager) {
        if (transfersJob != null) return
        val scope = serviceScope ?: return
        transfersJob = scope.launch {
            kotlinx.coroutines.flow.combine(manager.transfers, manager.fileOffers) { t, o -> t to o }
                .sample(500)
                .collect { (transfers, offers) -> showTransfers(transfers, offers) }
        }
    }

    private fun showTransfers(
        transfers: List<com.mazeconnect.core.IncomingTransfer>,
        offers: List<com.mazeconnect.core.PendingFileOffer>,
    ) {
        val notifications = getSystemService(NotificationManager::class.java)
        val active = transfers.filter { !it.done && !it.waiting }
        val tap = PendingIntent.getActivity(
            this,
            6,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        if (offers.isNotEmpty()) {
            val from = offers.first().deviceName
            notifications.notify(
                OFFER_NOTIFICATION_ID,
                NotificationCompat.Builder(this, OPEN_CHANNEL_ID)
                    .setContentTitle(getString(R.string.transfer_offer_title, from))
                    .setContentText(
                        resources.getQuantityString(R.plurals.transfer_offer_text, offers.size, offers.size)
                    )
                    .setSmallIcon(R.drawable.ic_notification)
                    .setContentIntent(tap)
                    .setOnlyAlertOnce(true)
                    .setAutoCancel(true)
                    .build(),
            )
        } else {
            notifications.cancel(OFFER_NOTIFICATION_ID)
        }
        if (active.isEmpty()) {
            notifications.cancel(TRANSFER_NOTIFICATION_ID)
            return
        }
        val total = active.sumOf { it.total }.coerceAtLeast(1)
        val done = active.sumOf { it.received }
        val percent = ((done * 100) / total).toInt().coerceIn(0, 100)
        val title = if (active.size == 1) active.first().filename
                    else resources.getQuantityString(R.plurals.transfer_progress_many, active.size, active.size)
        notifications.notify(
            TRANSFER_NOTIFICATION_ID,
            NotificationCompat.Builder(this, TRANSFERS_CHANNEL_ID)
                .setContentTitle(title)
                .setContentText(getString(R.string.transfer_progress_text, percent))
                .setSmallIcon(R.drawable.ic_notification)
                .setProgress(100, percent, false)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(tap)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build(),
        )
    }

    private fun createTransfersChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            TRANSFERS_CHANNEL_ID,
            getString(R.string.transfers_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.transfers_channel_description)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun createPairingChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            PAIRING_CHANNEL_ID,
            getString(R.string.pairing_channel_name),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = getString(R.string.pairing_channel_description)
        }
        manager.createNotificationChannel(channel)
    }

    private fun createChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.link_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.link_channel_description)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun createOpenOnPhoneChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            OPEN_CHANNEL_ID,
            getString(R.string.open_on_phone_channel_name),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = getString(R.string.open_on_phone_channel_description)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.link_notification_title))
            .setContentText(getString(R.string.link_notification_text))
            .setSmallIcon(R.drawable.ic_notification)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

    companion object {
        private const val TAG = "MazeConnectService"

        /** Fired by the live notification's Refresh action. */
        const val ACTION_REFRESH_STATUS = "com.mazeconnect.app.REFRESH_STATUS"
        private const val CHANNEL_ID = "maze-connect-link"
        private const val NOTIFICATION_ID = 1
        private const val OPEN_CHANNEL_ID = "maze-connect-open"
        private const val OPEN_NOTIFICATION_ID = 2
        private const val PAIRING_CHANNEL_ID = "maze-connect-pairing"
        private const val PAIRING_NOTIFICATION_ID = 3
        private const val APPROVAL_CHANNEL_ID = "maze-connect-approval"
        private const val APPROVAL_NOTIFICATION_ID = 4
        private const val LOCKED_NOTIFICATION_ID = 5
        private const val TRANSFER_NOTIFICATION_ID = 6
        private const val OFFER_NOTIFICATION_ID = 7
        private const val TRANSFERS_CHANNEL_ID = "maze-connect-transfers"

        fun start(context: Context) {
            context.startForegroundService(Intent(context, MazeConnectService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, MazeConnectService::class.java))
        }

        /**
         * The live manager, for anything outside the ViewModel that needs to
         * reach it. A reference, not ownership — nothing here may start or
         * stop it.
         */
        @Volatile
        private var sharedManager: DeviceManager? = null

        fun attachManager(manager: DeviceManager?) {
            sharedManager = manager
        }

        /** The live manager, or null when the app is not running. Used by the
         *  controls widget, which has no other way to reach it. */
        fun manager(): DeviceManager? = sharedManager

    }
}
