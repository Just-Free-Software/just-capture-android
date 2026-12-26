package fyi.justfreesoftware.justcapture

import android.app.Application
import android.content.Context
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import fyi.justfreesoftware.justcapture.config.EmailSettings
import fyi.justfreesoftware.justcapture.data.SessionStore
import fyi.justfreesoftware.justcapture.data.Settings
import fyi.justfreesoftware.justcapture.model.LocationPoint
import fyi.justfreesoftware.justcapture.model.RecordingSession
import fyi.justfreesoftware.justcapture.services.BackgroundSyncWorker
import fyi.justfreesoftware.justcapture.services.CameraManager
import fyi.justfreesoftware.justcapture.services.ClipRecovery
import fyi.justfreesoftware.justcapture.services.DriveStorageManager
import fyi.justfreesoftware.justcapture.services.EmailQueueManager
import fyi.justfreesoftware.justcapture.services.GmailService
import fyi.justfreesoftware.justcapture.services.GoogleAuthManager
import fyi.justfreesoftware.justcapture.services.GoogleDriveService
import fyi.justfreesoftware.justcapture.services.LocationManager
import fyi.justfreesoftware.justcapture.services.NetworkMonitor
import fyi.justfreesoftware.justcapture.services.SharedFolderStore
import fyi.justfreesoftware.justcapture.services.UploadQueueManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/**
 * Dependency graph for the app, mirroring the iOS app's environment objects.
 * Built once in [JustCaptureApplication.onCreate]; lives for the process, so
 * uploads and email retries keep running while the process is alive. When
 * the app is left with work unfinished, [BackgroundSyncWorker] brings the
 * process back to carry on.
 */
class AppGraph(private val context: Context, val appScope: CoroutineScope) {
    val settings = Settings(context)
    val sessionStore = SessionStore(context)
    val networkMonitor = NetworkMonitor(context, appScope)
    val authManager = GoogleAuthManager(context, appScope) { networkMonitor.isOnline }
    val cameraManager = CameraManager(context, appScope)
    val locationManager = LocationManager(context, appScope) { settings.includeLocationInEmail }
    val driveStorageManager = DriveStorageManager(sessionStore, authManager, appScope)
    val emailQueueManager =
        EmailQueueManager(context, sessionStore, authManager, locationManager, networkMonitor, appScope)
    val uploadQueueManager = UploadQueueManager(sessionStore, authManager, networkMonitor, appScope)
    val sharedFolderStore = SharedFolderStore(context)

    private var storageEmailSentForSessionId: String? = null
    private var lastFailedRetryMs: Long? = null

    /** Completed once interrupted clips are recovered; nothing uploads before that. */
    private val started = CompletableDeferred<Unit>()

    /** Uploads or emails are running or waiting to retry. */
    val hasActiveWork: Boolean
        get() = uploadQueueManager.hasActiveWork || emailQueueManager.hasActiveWork

    /** Clips or emails are unfinished. Signed out, there's nothing the app could do about them. */
    val hasOutstandingWork: Boolean
        get() = authManager.isSignedIn.value &&
            (uploadQueueManager.hasUnfinishedClips || emailQueueManager.hasOutstandingWork)

    init {
        uploadQueueManager.onFolderCreated = { sessionId -> emailQueueManager.sendLinkFollowUps(sessionId) }
        uploadQueueManager.onChunkUploaded = { chunk -> driveStorageManager.recordUpload(chunk.fileSizeBytes) }

        appScope.launch {
            authManager.isSignedIn.collect { signedIn ->
                if (signedIn) {
                    // Drain anything left over from a previous launch or a
                    // previous sign-in: pending chunk uploads and unsent emails.
                    sweep()
                    launch { uploadQueueManager.checkPublicSharing() }
                } else {
                    // Signing out hides the camera; don't keep recording unseen.
                    cameraManager.stopRecording()
                    uploadQueueManager.resetAccountState()
                    driveStorageManager.reset()
                }
            }
        }

        // Drive filling up mid-recording: show "Drive full" right away rather
        // than the last free-space figure, and tell the people notified once
        // per session that clips will be late.
        appScope.launch {
            uploadQueueManager.storageExceeded.collect { exceeded ->
                if (!exceeded) return@collect
                driveStorageManager.markOutOfStorage()
                sendStorageEmailOnce(EmailSettings.STORAGE_FULL_NOTE)
            }
        }

        // Gmail shares the account's storage with Drive, so a full account may
        // not be able to send at all. This warning goes out while it still can.
        appScope.launch {
            combine(driveStorageManager.quota, driveStorageManager.forcedOutOfStorage) { quota, forcedOut ->
                DriveStorageManager.shouldSendLowStorageEmail(quota, forcedOut)
            }.distinctUntilChanged().collect { shouldSend ->
                if (shouldSend) sendStorageEmailOnce(EmailSettings.STORAGE_LOW_NOTE)
            }
        }

        networkMonitor.onRestored = { sweep() }

        // Single place that finalizes a session, whichever path stopped
        // recording (stop button, backgrounding, sign-out, camera failure).
        appScope.launch {
            snapshotFlow { cameraManager.isRecording }
                .distinctUntilChanged()
                .drop(1)
                .collect { recording ->
                    if (!recording) {
                        locationManager.stopTracking()
                        sessionStore.finalizeActive()?.let { uploadQueueManager.updatePlaylist(it.id) }
                    }
                }
        }
    }

    /** Call once the graph is built. Recovers clips, then restores sign-in, which starts the first sweep. */
    fun start() {
        appScope.launch {
            ClipRecovery.recoverInterruptedClips(sessionStore)
            started.complete(Unit)
            authManager.restoreSignIn()
        }
    }

    suspend fun awaitStarted() = started.await()

    /** Has the clips uploaded later if the app or phone dies while recording. */
    internal fun coverRecording() {
        if (authManager.isSignedIn.value) BackgroundSyncWorker.scheduleInCaseRecordingDies(context)
    }

    /**
     * Restarts whatever isn't running. Safe to call often: it does nothing
     * for clips and emails already in progress, and tries that have failed
     * are only restarted once per [FAILED_RETRY_INTERVAL_MS].
     */
    fun sweep() {
        if (!started.isCompleted || !authManager.isSignedIn.value) return
        val now = System.currentTimeMillis()
        val retryFailed = lastFailedRetryMs?.let { now - it >= FAILED_RETRY_INTERVAL_MS } ?: true
        if (retryFailed) lastFailedRetryMs = now
        appScope.launch {
            uploadQueueManager.resumePendingUploads(retryFailed)
            emailQueueManager.resumeAll(retryFailed)
            // An email is waiting on a link, with no clip to create the folder.
            emailQueueManager.jobs.value.filter { it.needsLinkFollowUp }.map { it.sessionId }.toSet()
                .forEach { uploadQueueManager.prepareFolder(it) }
        }
    }

    /** At most one storage email per recording, low or full. */
    internal suspend fun sendStorageEmailOnce(note: String) {
        val session = sessionStore.currentSession ?: return
        if (!session.isActive || storageEmailSentForSessionId == session.id) return
        storageEmailSentForSessionId = session.id
        val email = EmailSettings.from(settings, authManager.userName.value, authManager.userEmail.value)
        if (email.canSend) {
            enqueueEmail(session.id, EmailSettings.storageSubject(authManager.userEmail.value), note, email)
        }
    }

    private companion object {
        /** Failed work gets a fresh set of tries at most this often, however many things ask. */
        const val FAILED_RETRY_INTERVAL_MS = 60_000L
    }
}

/**
 * Starts a recording session: the camera right away, then the session
 * record, its Drive folder (so the email can carry the link) and the notification
 * email. Returns false if the previous recording is still finishing.
 */
fun AppGraph.startRecording(): Boolean {
    // The previous recording's last chunk is still being written.
    if (cameraManager.isRecording || cameraManager.isFinishing) return false
    uploadQueueManager.storageExceeded.value = false
    val duration = settings.chunkDurationSec
    val session = RecordingSession.new(duration)
    val directory = sessionStore.directory(session.id).apply { mkdirs() }

    val savesLocation = settings.includeLocationInEmail
    cameraManager.onChunkCompleted = { chunk ->
        appScope.launch {
            sessionStore.appendChunk(session.id, chunk)
            if (cameraManager.isRecording) coverRecording()
            // Saved before the upload below, which also sends the trail to Drive.
            if (savesLocation && settings.includeLocationInEmail && locationManager.permissionGranted) {
                val fix = locationManager.lastKnownFix
                sessionStore.update(session.id) {
                    it.addingClipToTrail(fix, chunk.fileName, System.currentTimeMillis())
                }
            }
            uploadQueueManager.enqueue(session.id, chunk.id)
        }
    }
    if (savesLocation) {
        locationManager.startTracking { fix ->
            appScope.launch {
                sessionStore.update(session.id) { it.addingStartToTrail(fix, System.currentTimeMillis()) }
                uploadQueueManager.updateLocationFile(session.id)
            }
        }
    }
    cameraManager.startRecording(duration, directory)

    appScope.launch {
        sessionStore.add(session)
        coverRecording()
        // Marks the folder for sharing before it's created below. The first
        // send waits briefly for the folder so the email carries the link, but
        // goes out without it rather than stall on a bad network. Retried
        // automatically if the connection is poor.
        val email = EmailSettings.from(settings, authManager.userName.value, authManager.userEmail.value)
        if (email.canSend) enqueueEmail(session.id, email.subject, email.note, email)
        // Already low, so nothing will change and trigger the warning.
        if (driveStorageManager.shouldSendLowStorageEmail()) {
            sendStorageEmailOnce(EmailSettings.STORAGE_LOW_NOTE)
        }
        // Create the Drive folder right away so its link is ready for the
        // email and the playlist can be built.
        uploadQueueManager.prepareFolder(session.id)
        if (savesLocation) launch { saveStartLocation(session.id, session.startEpochMs) }
    }
    return true
}

/**
 * Records where the session started, whether or not anyone is notified. A
 * recent fix is saved right away in case GPS never answers, then replaced by
 * one taken after recording started; a rough one keeps being replaced for a
 * while in case GPS catches up with the network. The rest of the route is the
 * trail.
 */
private suspend fun AppGraph.saveStartLocation(sessionId: String, startEpochMs: Long) {
    val deadline = System.currentTimeMillis() + START_LOCATION_WAIT_MS
    var savedFixAt: Long? = null
    while (System.currentTimeMillis() < deadline && settings.includeLocationInEmail) {
        val fix = locationManager.freshFix()
        if (fix != null) {
            val session = sessionStore.session(sessionId) ?: return
            val address = locationManager.address(fix)
            if (savedFixAt != fix.timeMs || (session.locationAddress == null && address != null)) {
                savedFixAt = fix.timeMs
                sessionStore.update(sessionId) {
                    it.copy(
                        latitude = fix.latitude,
                        longitude = fix.longitude,
                        locationAddress = address,
                        locationEpochMs = fix.timeMs
                    )
                }
                uploadQueueManager.updateLocationFile(sessionId)
            }
            val isPrecise = (fix.accuracyMeters ?: 0.0) <= LocationPoint.STREET_ADDRESS_MAX_ACCURACY_M
            if (fix.timeMs >= startEpochMs && address != null && isPrecise) return
        }
        delay(START_LOCATION_POLL_MS)
    }
}

private const val START_LOCATION_WAIT_MS = 30_000L
private const val START_LOCATION_POLL_MS = 250L

private suspend fun AppGraph.enqueueEmail(sessionId: String, subject: String, note: String, settings: EmailSettings) {
    uploadQueueManager.requestLinkSharing(sessionId)
    emailQueueManager.enqueue(
        sessionId = sessionId,
        recipients = settings.recipients,
        subject = subject,
        bodyNote = note,
        includeLocation = settings.includeLocation
    )
}

class JustCaptureApplication : Application() {

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    lateinit var graph: AppGraph
        private set

    override fun onCreate() {
        super.onCreate()
        GoogleDriveService.init(this)
        GmailService.init(this)
        graph = AppGraph(this, appScope)

        graph.start()

        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                graph.locationManager.refreshPermission()
                // Back on screen: retries now, rather than leaving failed
                // work until the next launch.
                graph.sweep()
            }

            // When the user switches away, the camera is released, so any
            // further chunks would be empty. Stop recording cleanly; the
            // isRecording observer above finalizes the session.
            override fun onStop(owner: LifecycleOwner) {
                graph.cameraManager.stopRecording()
                // The last clip is still being finished, so this can't wait
                // to see whether there's anything left to upload.
                if (graph.authManager.isSignedIn.value) BackgroundSyncWorker.schedule(this@JustCaptureApplication)
            }
        })
    }
}
