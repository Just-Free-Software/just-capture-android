package fyi.justfreesoftware.justcapture.services

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import fyi.justfreesoftware.justcapture.util.RetryPolicy
import java.io.InterruptedIOException
import java.net.SocketException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Tells the retry loops whether the phone has a connection, so being offline
 * doesn't use up a clip's or email's retries, and so they try again as soon as
 * the connection returns instead of sitting out a long backoff.
 *
 * State is only touched from [scope], which runs on the main thread.
 */
class NetworkMonitor(context: Context, private val scope: CoroutineScope) {
    /** Assumed online if the system can't be asked, so a wrong reading can only cost a retry. */
    var isOnline = true
        private set

    /** Called when a returning, new or newly working connection has settled. */
    var onRestored: (() -> Unit)? = null

    private var currentNetwork: Network? = null

    /** Android has confirmed the network reaches the internet, not just that it's joined. */
    private var isValidated = false

    private var settleJob: Job? = null
    private val restored = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    init {
        try {
            val manager = context.getSystemService(ConnectivityManager::class.java)
            // With no network at all, no callback arrives to say so.
            currentNetwork = manager.activeNetwork
            isOnline = currentNetwork != null
            isValidated = manager.getNetworkCapabilities(currentNetwork).isValidated()
            manager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    scope.launch { connected(network) }
                }

                override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                    val validated = capabilities.isValidated()
                    scope.launch { validationChanged(validated) }
                }

                override fun onLost(network: Network) {
                    scope.launch { disconnected() }
                }
            })
        } catch (e: SecurityException) {
            Log.w(TAG, "Can't watch the network: ${e.message}")
        }
    }

    /** Also called when the phone switches networks without a gap, e.g. from Wi-Fi to mobile data. */
    private fun connected(network: Network) {
        if (isOnline && network == currentNetwork) return
        isOnline = true
        currentNetwork = network
        announceOnceSettled()
    }

    /** A weak signal or a Wi-Fi login page can leave the phone connected with no internet until this turns true. */
    private fun validationChanged(validated: Boolean) {
        if (validated == isValidated) return
        isValidated = validated
        if (validated && isOnline) announceOnceSettled()
    }

    private fun disconnected() {
        isOnline = false
        isValidated = false
        currentNetwork = null
        settleJob?.cancel()
        settleJob = null
    }

    private fun announceOnceSettled() {
        settleJob?.cancel()
        settleJob = scope.launch {
            delay(SETTLE_DELAY_MS)
            if (!isOnline) return@launch
            restored.tryEmit(Unit)
            onRestored?.invoke()
        }
    }

    private fun NetworkCapabilities?.isValidated() =
        this?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true

    /**
     * Whether a failure came from not reaching the internet. These don't use up
     * retries, since nothing reached Google. A failed name lookup counts, but it
     * can also happen while connected, so [waitUntilReachable] decides how long
     * to wait.
     */
    fun isUnreachable(error: Throwable): Boolean = !isOnline || error is UnknownHostException

    /**
     * Waits after an [isUnreachable] failure. With no network, that's until one
     * returns. Connected, there may be no return to wait for, so it backs off
     * by [failures] in a row, up to [MAX_CONNECTED_WAIT_MS].
     */
    suspend fun waitUntilReachable(failures: Int) {
        val timeoutMs = if (isOnline) {
            minOf(MAX_CONNECTED_WAIT_MS, (RetryPolicy.delayForAttempt(failures) * 1000).toLong())
        } else {
            RetryPolicy.MAX_DELAY_MS
        }
        waitForRestoredConnection(timeoutMs)
    }

    /**
     * Whether the connection dropped or timed out, rather than Google refusing.
     * On a weak signal several can fail in a row, so a long wait after them
     * would only waste the moments when it works.
     */
    fun isConnectionDrop(error: Throwable): Boolean =
        error is SocketException || error is InterruptedIOException || error is SSLException

    /**
     * Returns after [timeoutMs] or when a working connection turns up,
     * whichever is first. The timeout means a wrong reading of the network
     * can only delay a retry, not stop it.
     */
    suspend fun waitForRestoredConnection(timeoutMs: Long) {
        withTimeoutOrNull(timeoutMs) { restored.first() }
    }

    companion object {
        private const val TAG = "NetworkMonitor"

        /**
         * A connection that returns has to hold for this long before anything
         * retries, so a flapping connection can't turn into a burst of requests.
         */
        private const val SETTLE_DELAY_MS = 2_000L

        /** Longest wait after a connection problem while the phone still has a network. */
        const val MAX_CONNECTED_WAIT_MS = 60_000L
    }
}
