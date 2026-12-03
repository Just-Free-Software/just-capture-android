package fyi.justfreesoftware.justcapture

import fyi.justfreesoftware.justcapture.config.EmailSettings
import fyi.justfreesoftware.justcapture.model.UploadStatus
import fyi.justfreesoftware.justcapture.model.VideoChunk
import fyi.justfreesoftware.justcapture.services.DriveException
import fyi.justfreesoftware.justcapture.services.DriveStorageManager
import fyi.justfreesoftware.justcapture.services.DriveStorageQuota
import fyi.justfreesoftware.justcapture.services.GoogleDriveService
import fyi.justfreesoftware.justcapture.util.RetryPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StorageAndUploadTest {
    private val gib = 1024L * 1024 * 1024

    private fun shouldEmail(quota: DriveStorageQuota?, forcedOut: Boolean = false) =
        DriveStorageManager.shouldSendLowStorageEmail(quota, forcedOut)

    @Test
    fun lowStorageEmailOnlyWhenNearlyFull() {
        assertTrue(shouldEmail(DriveStorageQuota(limit = 15 * gib, usage = 15 * gib - 1)))
        assertTrue(shouldEmail(DriveStorageQuota(limit = 15 * gib, usage = 14 * gib + 1)))
        assertFalse(shouldEmail(DriveStorageQuota(limit = 15 * gib, usage = 14 * gib)))
        // Out of space is the storage-full email's job.
        assertFalse(shouldEmail(DriveStorageQuota(limit = 15 * gib, usage = 15 * gib)))
        assertFalse(shouldEmail(DriveStorageQuota(limit = 15 * gib, usage = 15 * gib - 1), forcedOut = true))
        // Unlimited, or not known yet.
        assertFalse(shouldEmail(DriveStorageQuota(limit = null, usage = 5 * gib)))
        assertFalse(shouldEmail(null))
    }

    @Test
    fun storageSubjectNamesTheAccount() {
        assertEquals(
            "Action Needed: Free up space on someone@example.com's Google Drive for Just Capture",
            EmailSettings.storageSubject(" someone@example.com ")
        )
        assertEquals(
            "Action Needed: Free up space on the Google Drive for Just Capture",
            EmailSettings.storageSubject(null)
        )
    }

    @Test
    fun resumesAfterTheLastByteDriveHas() {
        assertEquals(0L, GoogleDriveService.nextUploadOffset(null))
        assertEquals(2_097_152L, GoogleDriveService.nextUploadOffset("bytes=0-2097151"))
        assertEquals(0L, GoogleDriveService.nextUploadOffset("nonsense"))
    }

    @Test
    fun retriesBackOffToTwentyMinutesAndKeepGoing() {
        // Shared by uploads, emails and the Drive-full check.
        assertEquals(5.0, RetryPolicy.delayForAttempt(1), 0.0)
        assertEquals(10.0, RetryPolicy.delayForAttempt(2), 0.0)
        assertEquals(20 * 60.0, RetryPolicy.delayForAttempt(RetryPolicy.MAX_ATTEMPTS), 0.0)
        assertEquals(20 * 60.0, RetryPolicy.delayForAttempt(100), 0.0)
    }

    @Test
    fun clipIsFlaggedOnceItHasUsedItsTries() {
        val chunk = VideoChunk(id = "c", index = 0, localPath = "/x/chunk_0.mp4", createdAtEpochMs = 0)
        assertFalse(chunk.copy(uploadAttempts = RetryPolicy.MAX_ATTEMPTS - 1).isStillTrying)
        assertTrue(chunk.copy(uploadAttempts = RetryPolicy.MAX_ATTEMPTS).isStillTrying)
        assertTrue(chunk.copy(uploadAttempts = RetryPolicy.MAX_ATTEMPTS).needsAttention)
        assertFalse(chunk.copy(uploadAttempts = RetryPolicy.MAX_ATTEMPTS, status = UploadStatus.UPLOADED).isStillTrying)
        assertTrue(chunk.copy(status = UploadStatus.FAILED).needsAttention)
    }

    @Test
    fun uploadErrorReasonComesFromDrivesBody() {
        val body = """{"error":{"errors":[{"reason":"backendError","message":"Backend Error"}],"code":503,"message":"Backend Error"}}"""
        assertEquals("backendError: Backend Error", GoogleDriveService.errorReason(body))
        assertEquals("RESOURCE_EXHAUSTED", GoogleDriveService.errorReason("""{"error":{"status":"RESOURCE_EXHAUSTED"}}"""))
        assertNull(GoogleDriveService.errorReason("<html>Service Unavailable</html>"))
    }

    @Test
    fun onlyBusyAndServerErrorsSkipUsingATry() {
        assertTrue(DriveException.UploadFailed(429, null).isTransientServerError)
        assertTrue(DriveException.UploadFailed(500, null).isTransientServerError)
        assertTrue(DriveException.UploadFailed(503, "backendError").isTransientServerError)
        assertFalse(DriveException.UploadFailed(400, null).isTransientServerError)
        assertFalse(DriveException.UploadFailed(403, "forbidden").isTransientServerError)
        assertFalse(DriveException.UploadFailed(404, null).isTransientServerError)
    }
}
