package fyi.justfreesoftware.justcapture

import android.content.Context
import android.content.ContextWrapper
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import com.google.android.gms.auth.api.identity.AuthorizationClient
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.tasks.Tasks
import fyi.justfreesoftware.justcapture.config.AppConfig
import fyi.justfreesoftware.justcapture.data.SessionStore
import fyi.justfreesoftware.justcapture.model.EmailStatus
import fyi.justfreesoftware.justcapture.model.RecordingSession
import fyi.justfreesoftware.justcapture.model.UploadStatus
import fyi.justfreesoftware.justcapture.model.VideoChunk
import fyi.justfreesoftware.justcapture.services.EmailQueueManager
import fyi.justfreesoftware.justcapture.services.GmailService
import fyi.justfreesoftware.justcapture.services.GoogleAuthManager
import fyi.justfreesoftware.justcapture.services.GoogleDriveService
import fyi.justfreesoftware.justcapture.services.LocationManager
import fyi.justfreesoftware.justcapture.services.NetworkMonitor
import fyi.justfreesoftware.justcapture.services.UploadQueueManager
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.lang.reflect.Proxy
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities

/**
 * Runs the real upload and email queues, store and network monitor against an
 * in-process stand-in for Drive and Gmail that can fail in specific ways.
 * Nothing reaches Google. The clock is virtual, so long waits pass quickly.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class FlakyNetworkTest {
    private val target: Context = RuntimeEnvironment.getApplication()
    private val root = File(target.cacheDir, "flaky-${UUID.randomUUID()}").apply { mkdirs() }

    /** Keeps the test's files and settings away from the app's own. */
    private val context = object : ContextWrapper(target) {
        override fun getFilesDir(): File = root
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int) = target.getSharedPreferences("flaky_$name", mode)
    }
    private val google = FakeGoogle()

    private inner class Process {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val store = SessionStore(context)
        val network = NetworkMonitor(context, scope)
        val auth = GoogleAuthManager(context, scope) { network.isOnline }.also { signInFake(it) }
        val uploads = UploadQueueManager(store, auth, network, scope)
        val emails =
            EmailQueueManager(context, store, auth, LocationManager(context, scope) { false }, network, scope)

        init {
            uploads.onFolderCreated = { emails.sendLinkFollowUps(it) }
            network.onRestored = { sweep() }
        }

        fun sweep() {
            scope.launch {
                uploads.resumePendingUploads(true)
                emails.resumeAll(true)
            }
        }
    }

    private lateinit var app: Process

    @Before
    fun setUp() {
        target.getSharedPreferences("flaky_just_capture_auth", Context.MODE_PRIVATE).edit()
            .putString("accountEmail", "tester@example.com").commit()
        intercept(GoogleDriveService, google)
        intercept(GmailService, google)
        airplane(false)
        app = launchApp()
    }

    @After
    fun tearDown() {
        app.scope.cancel()
        intercept(GoogleDriveService, null)
        intercept(GmailService, null)
        airplane(false)
        root.deleteRecursively()
    }

    // ---- Uploads ----

    @Test
    fun clipsRecordedOfflineUploadWhenTheConnectionReturns() {
        airplane(true)
        val session = record(clips = 4, bytes = 3 * MB)
        pump(4_000)
        assertEquals(0, google.count("piece"))
        airplane(false)
        awaitUploaded(session, 30_000)
        assertEquals("offline time must not use tries", 0, chunks(session).sumOf { it.uploadAttempts })
        assertAllArrivedOnce(session)
    }

    @Test
    fun clipSurvivesAFlappingConnection() {
        google.latencyMs = 40
        val session = record(clips = 3, bytes = 9 * MB)
        repeat(3) {
            pump(1_500)
            airplane(true)
            pump(2_000)
            airplane(false)
        }
        awaitUploaded(session, 60_000)
        assertAllArrivedOnce(session)
    }

    @Test
    fun oneFailedLookupWhileConnectedDoesNotStallTheClip() {
        val began = SystemClock.elapsedRealtime()
        google.failFirst("begin", 1) { UnknownHostException("Unable to resolve host") }
        val session = record(clips = 1, bytes = MB)
        pump(8_000)
        // What reopening the app does.
        onMain { app.sweep() }
        awaitUploaded(session, 1_500_000)
        assertTrue("stalled", SystemClock.elapsedRealtime() - began < 60_000)
    }

    @Test
    fun droppedConnectionResumesInsteadOfStartingOver() {
        google.failNth("piece", 2) { SocketException("Connection reset") }
        val session = record(clips = 1, bytes = 7 * MB)
        awaitUploaded(session, 30_000)
        assertAllArrivedOnce(session)
        assertEquals("bytes accepted twice", 0, google.duplicateBytes.get())
    }

    @Test
    fun lostFinalReplyDoesNotDuplicateTheClip() {
        google.loseReplyOnce("last-piece")
        val session = record(clips = 1, bytes = 3 * MB)
        awaitUploaded(session, 30_000)
        assertAllArrivedOnce(session)
    }

    @Test
    fun pieceOnlyPartlyKeptByDriveStillArrivesIntact() {
        google.keepOnlyHalfOfFirstPiece = true
        val session = record(clips = 1, bytes = 7 * MB)
        awaitUploaded(session, 60_000)
        log("partly kept piece: ${google.count("piece")} pieces, rejected ${google.rejectedPieces.get()}")
        assertAllArrivedOnce(session)
        assertEquals("pieces sent from the wrong place", 0, google.rejectedPieces.get())
    }

    @Test
    fun slowProgressIsNotPunishedWithGrowingWaits() {
        // One piece gets through per connection.
        var sinceDrop = 0
        google.before =
            { kind -> if (kind == "piece" && ++sinceDrop % 2 == 0) SocketTimeoutException("timeout") else null }
        val started = SystemClock.elapsedRealtime()
        val session = record(clips = 1, bytes = 10 * MB)
        awaitUploaded(session, 60_000)
        val seconds = (SystemClock.elapsedRealtime() - started) / 1000
        log("5-piece clip, one piece per connection: ${seconds}s")
        assertAllArrivedOnce(session)
        assertTrue("took ${seconds}s though every try made progress", seconds < 40)
    }

    @Test
    fun halfOfAllRequestsFailing() {
        val random = Random(7)
        google.before = { if (random.nextBoolean()) SocketTimeoutException("timeout") else null }
        val session = record(clips = 3, bytes = 3 * MB)
        val started = SystemClock.elapsedRealtime()
        awaitUploaded(session, 600_000)
        log("50% loss, 3 clips: ${(SystemClock.elapsedRealtime() - started) / 1000}s")
        assertAllArrivedOnce(session)
    }

    @Test
    fun clipContinuesAfterTheAppIsKilledMidUpload() {
        google.failWhile("piece", { google.count("piece") > 1 && !google.healed }) { SocketException("reset") }
        val session = record(clips = 2, bytes = 7 * MB)
        assertTrue(waitUntil(15_000) { google.count("piece") >= 2 })
        pump(500)
        app.scope.cancel()
        google.healed = true
        app = launchApp()
        onMain { app.sweep() }
        awaitUploaded(session, 30_000)
        assertAllArrivedOnce(session)
        assertEquals("bytes accepted twice", 0, google.duplicateBytes.get())
    }

    @Test
    fun lostFolderReplyKeepsClipsTogether() {
        google.loseReplyOnce("folder")
        val session = record(clips = 3, bytes = MB)
        awaitUploaded(session, 60_000)
        log("folders created: ${google.folders.get()}")
        assertAllArrivedOnce(session)
        assertEquals("clips split across folders", 1, google.finished().map { it.parent }.toSet().size)
    }

    // ---- Email ----

    @Test
    fun oneFailedLookupWhileConnectedDoesNotStallTheEmail() {
        google.failFirst("gmail", 1) { UnknownHostException("Unable to resolve host") }
        val session = record(clips = 0, bytes = 0)
        email(session)
        pump(8_000)
        onMain { app.sweep() }
        val began = SystemClock.elapsedRealtime()
        waitUntil(1_500_000) { sent() == 1 }
        val waited = (SystemClock.elapsedRealtime() - began) / 1000 + 8
        log("email sent=${sent()} after ${waited}s")
        assertTrue("email took ${waited}s with a working connection", waited < 60)
    }

    @Test
    fun emailQueuedOfflineGoesOutOnceWithTheLink() {
        airplane(true)
        val session = record(clips = 1, bytes = MB)
        email(session)
        pump(11_000)
        airplane(false)
        assertTrue("email not sent", waitUntil(40_000) { sent() >= 1 })
        pump(6_000)
        log("offline email: ${google.emails.size} sent, links=${google.emails.map { "folders/" in it }}")
        assertTrue("no email carried the link", google.emails.any { "folders/" in it })
    }

    @Test
    fun lostGmailReplySendsAgainRatherThanRiskingNoAlert() {
        google.loseReplyOnce("gmail")
        email(record(clips = 0, bytes = 0))
        assertTrue(waitUntil(60_000) { sent() == 1 })
        assertEquals(2, google.emails.size)
    }

    @Test
    fun lookupsThatKeepFailingAreRetriedEveryMinute() {
        var fixed = false
        google.failWhile("gmail", { !fixed }) { UnknownHostException("Unable to resolve host") }
        email(record(clips = 0, bytes = 0))
        pump(15 * 60_000)
        assertTrue("too many tries: ${google.count("gmail")}", google.count("gmail") < 25)
        fixed = true
        assertTrue(waitUntil(75_000) { sent() == 1 })
    }

    // ---- Network changes ----

    @Test
    fun waitingClipGoesWhenTheNetworkStartsWorking() = wakesWaitingClip { validated(1, true) }

    @Test
    fun waitingClipGoesWhenThePhoneSwitchesNetwork() = wakesWaitingClip {
        networkCallbacks().forEach { it.onAvailable(ShadowNetwork.newInstance(2)) }
    }

    /** Fails until the wait is minutes long, then checks [event] cuts it short. */
    private fun wakesWaitingClip(event: () -> Unit) {
        networkCallbacks().forEach { it.onAvailable(ShadowNetwork.newInstance(1)) }
        validated(1, false)
        google.failWhile("begin", { !google.healed }) { IOException("Unexpected reply") }
        val session = record(clips = 1, bytes = MB)
        assertTrue(waitUntil(600_000) { chunks(session).single().uploadAttempts == 7 })
        google.healed = true
        pump(20_000)
        assertEquals(UploadStatus.PENDING, chunks(session).single().status)
        event()
        awaitUploaded(session, 10_000)
    }

    private fun networkCallbacks() =
        shadowOf(target.getSystemService(ConnectivityManager::class.java)).networkCallbacks.toList()

    private fun validated(network: Int, isValidated: Boolean) {
        val capabilities = ShadowNetworkCapabilities.newInstance()
        if (isValidated) shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        networkCallbacks().forEach { it.onCapabilitiesChanged(ShadowNetwork.newInstance(network), capabilities) }
    }

    // ---- Disk ----

    @Test
    fun damagedSessionListDoesNotLoseClips() {
        airplane(true)
        val session = record(clips = 2, bytes = MB)
        pump(1_000)
        app.scope.cancel()
        val list = File(root, "sessions.json")
        list.writeText(list.readText().dropLast(40))
        app = launchApp()
        // The next recording saves the list again.
        record(clips = 0, bytes = 0)
        assertEquals(2, chunks(session).size)
        assertTrue(File(root, "sessions.unreadable.json").exists())
        airplane(false)
        onMain { app.sweep() }
        awaitUploaded(session, 60_000)
    }

    // ---- Helpers ----

    private fun launchApp(): Process = onMainGet { Process() }

    private fun signInFake(auth: GoogleAuthManager) {
        val result = AuthorizationResult(null, "fake-token", null, AppConfig.OAUTH_SCOPES, null, null)
        val fake = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(AuthorizationClient::class.java)) {
                _,
                method,
                _
            ->
            when (method.name) {
                "authorize" -> Tasks.forResult(result)
                else -> throw UnsupportedOperationException(method.name)
            }
        }
        GoogleAuthManager::class.java.getDeclaredField("authClient").apply { isAccessible = true }.set(auth, fake)
        auth.isSignedIn.value = true
    }

    /** The clients are private, so the stand-in is added to them in place. */
    private fun intercept(service: Any, interceptor: Interceptor?) {
        val client = service.javaClass.getDeclaredField("client").apply { isAccessible = true }.get(service)
        OkHttpClient::class.java.getDeclaredField("interceptors").apply { isAccessible = true }
            .set(client, listOfNotNull(interceptor))
    }

    /** Stores a session with finished clips and queues them, as a recording does. */
    private fun record(clips: Int, bytes: Int): String {
        val id = "test_${UUID.randomUUID()}"
        val directory = app.store.directory(id).apply { mkdirs() }
        val made = (0 until clips).map { index ->
            val file = File(directory, "chunk_$index.mp4").apply { writeBytes(Random(index).nextBytes(bytes)) }
            VideoChunk(UUID.randomUUID().toString(), index, file.path, 0, 10.0, file.length())
        }
        app.scope.launch {
            app.store.add(RecordingSession(id = id, startEpochMs = 0, chunks = made, isActive = false))
            app.uploads.prepareFolder(id)
            made.forEach { app.uploads.enqueue(id, it.id) }
        }
        waitUntil(5_000) { app.store.session(id) != null }
        return id
    }

    private fun email(session: String) = onMain {
        app.emails.enqueue(session, listOf("friend@example.com"), "Test", "", includeLocation = false)
    }

    private fun sent() = onMainGet { app.emails.jobs.value.count { it.status == EmailStatus.SENT } }

    private fun chunks(session: String) = app.store.session(session)!!.chunks

    private fun awaitUploaded(session: String, timeoutMs: Long) {
        val started = SystemClock.elapsedRealtime()
        val done = waitUntil(timeoutMs) { chunks(session).all { it.status == UploadStatus.UPLOADED } }
        log("uploaded=$done after ${(SystemClock.elapsedRealtime() - started) / 1000}s; requests=${google.counts()}")
        assertTrue(
            "not uploaded after ${timeoutMs / 1000}s: " +
                chunks(session).map { "${it.status} tries=${it.uploadAttempts} ${it.lastUploadError}" },
            done
        )
    }

    private fun assertAllArrivedOnce(session: String) {
        val finished = google.finished()
        assertEquals("files on Drive", chunks(session).map { it.fileName }.sorted(), finished.map { it.name }.sorted())
        for (chunk in chunks(session)) {
            assertArrayEquals(File(chunk.localPath).readBytes(), finished.single { it.name == chunk.fileName }.bytes())
        }
    }

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition()) return true
            pump(200)
        }
        return condition()
    }

    private fun onMain(block: () -> Unit) = block()

    private fun <T> onMainGet(block: () -> T): T = block()

    /** Advances the virtual clock, holding it while a request or disk write is under way. */
    private fun pump(ms: Long) {
        val end = SystemClock.uptimeMillis() + ms
        while (SystemClock.uptimeMillis() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(2)
            while (google.inFlight.get() > 0) Thread.sleep(1)
            shadowOf(
                Looper.getMainLooper()
            ).idleFor(minOf(200L, end - SystemClock.uptimeMillis()), TimeUnit.MILLISECONDS)
        }
    }

    private fun airplane(on: Boolean) {
        if (google.online == !on) return
        google.online = !on
        val shadow = shadowOf(target.getSystemService(ConnectivityManager::class.java))
        val network = ShadowNetwork.newInstance(1)
        shadow.networkCallbacks.toList().forEach { if (on) it.onLost(network) else it.onAvailable(network) }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun log(message: String) = println("## " + message)
}

/** Answers the Drive and Gmail calls the queues make, keeping what a real server would keep. */
private class FakeGoogle : Interceptor {
    @Volatile var online = true
    val inFlight = AtomicInteger()
    class Upload(val name: String, val parent: String, val size: Long) {
        private val received = ByteArrayOutputStream()
        val id = "file_${UUID.randomUUID()}"
        val length get() = received.size().toLong()
        fun add(bytes: ByteArray, count: Int) = received.write(bytes, 0, count)
        fun bytes(): ByteArray = received.toByteArray()
    }

    private val uploads = linkedMapOf<String, Upload>()
    private val kinds = mutableListOf<String>()
    private val loseReply = mutableSetOf<String>()

    val emails = mutableListOf<String>()
    val folders = AtomicInteger()
    val duplicateBytes = AtomicInteger()
    val rejectedPieces = AtomicInteger()
    var keepOnlyHalfOfFirstPiece = false
    var latencyMs = 2L

    @Volatile
    var healed = false

    /** Returns an error to fail a request before it reaches the server. */
    @Volatile
    var before: (String) -> IOException? = { null }

    fun failFirst(kind: String, times: Int, error: () -> IOException) {
        val left = AtomicInteger(times)
        before = { if (it == kind && left.getAndDecrement() > 0) error() else null }
    }

    fun failNth(kind: String, n: Int, error: () -> IOException) {
        val seen = AtomicInteger()
        before = { if (it == kind && seen.incrementAndGet() == n) error() else null }
    }

    fun failWhile(kind: String, condition: () -> Boolean, error: () -> IOException) {
        before = { if (it == kind && condition()) error() else null }
    }

    fun loseReplyOnce(kind: String) {
        loseReply += kind
    }

    @Synchronized
    fun count(kind: String) = kinds.count { it == kind }

    @Synchronized
    fun counts() = kinds.groupingBy { it }.eachCount()

    @Synchronized
    fun finished() = uploads.values.filter { it.length == it.size }

    override fun intercept(chain: Interceptor.Chain): Response {
        inFlight.incrementAndGet()
        try {
            return serve(chain)
        } finally {
            inFlight.decrementAndGet()
        }
    }

    private fun serve(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val kind = kindOf(request)
        synchronized(this) { kinds += kind }
        Thread.sleep(latencyMs)
        val error = if (online) synchronized(this) { before(kind) } else UnknownHostException("Radios off")
        error?.let {
            println("## " + "failing $kind: $it")
            throw it
        }
        val response = synchronized(this) { answer(request, kind) }
        // The radio went away while the server was answering.
        if (!online) throw SocketException("Software caused connection abort")
        return response
    }

    private fun kindOf(request: Request): String {
        val url = request.url
        return when {
            "gmail" in url.host -> "gmail"

            url.encodedPath.startsWith("/session/") ->
                if (request.header("Content-Range")?.startsWith("bytes */") == true) "query" else "piece"

            url.queryParameter("uploadType") == "resumable" -> "begin"

            url.queryParameter("uploadType") == "multipart" -> "text"

            url.encodedPath.endsWith("/permissions") -> "share"

            url.encodedPath.endsWith("/about") -> "quota"

            request.method == "POST" -> "folder"

            else -> "check"
        }
    }

    private fun answer(request: Request, kind: String): Response {
        val body = Buffer().also { request.body?.writeTo(it) }
        val reply = when (kind) {
            "gmail" -> {
                val raw = JSONObject(body.readUtf8()).getString("raw")
                val mime = String(Base64.decode(raw, Base64.URL_SAFE))
                emails += String(Base64.decode(mime.substringAfter("\r\n\r\n"), Base64.DEFAULT))
                reply(request, 200, """{"id":"m"}""")
            }

            "folder" -> {
                val id = "folder_${folders.incrementAndGet()}"
                reply(request, 200, """{"id":"$id","webViewLink":"https://drive.google.com/drive/folders/$id"}""")
            }

            "check" -> reply(request, 200, """{"trashed":false,"capabilities":{"canAddChildren":true}}""")

            "quota" -> reply(request, 200, """{"storageQuota":{"usage":"0"}}""")

            "begin" -> {
                val metadata = JSONObject(body.readUtf8())
                val url = "https://www.googleapis.com/session/${UUID.randomUUID()}"
                uploads[url] = Upload(
                    metadata.getString("name"),
                    metadata.getJSONArray("parents").getString(0),
                    request.header("X-Upload-Content-Length")!!.toLong()
                )
                reply(request, 200, "").newBuilder().header("Location", url).build()
            }

            "query" -> status(request, uploads.getValue(request.url.toString()))

            "piece" -> piece(request, body.readByteArray())

            else -> reply(request, 200, """{"id":"$kind"}""")
        }
        val isLast = kind == "piece" && reply.code == 200
        if (loseReply.remove(if (isLast) "last-piece" else kind)) throw SocketTimeoutException("timeout (reply lost)")
        return reply
    }

    private fun piece(request: Request, bytes: ByteArray): Response {
        val upload = uploads.getValue(request.url.toString())
        val offset = request.header("Content-Range")!!.substringAfter("bytes ").substringBefore('-').toLong()
        if (offset < upload.length) duplicateBytes.addAndGet((upload.length - offset).toInt())
        if (offset != upload.length) {
            rejectedPieces.incrementAndGet()
            return reply(request, 400, """{"error":{"message":"Wrong offset $offset, have ${upload.length}"}}""")
        }
        val keep = if (keepOnlyHalfOfFirstPiece) bytes.size / 2 else bytes.size
        keepOnlyHalfOfFirstPiece = false
        upload.add(bytes, keep)
        return status(request, upload)
    }

    private fun status(request: Request, upload: Upload): Response = if (upload.length == upload.size) {
        reply(request, 200, """{"id":"${upload.id}"}""")
    } else {
        reply(request, 308, "").newBuilder()
            .apply { if (upload.length > 0) header("Range", "bytes=0-${upload.length - 1}") }.build()
    }

    private fun reply(request: Request, code: Int, body: String) = Response.Builder()
        .request(request).protocol(Protocol.HTTP_1_1).code(code).message("fake")
        .body(body.toResponseBody("application/json".toMediaType())).build()
}

private const val MB = 1024 * 1024
