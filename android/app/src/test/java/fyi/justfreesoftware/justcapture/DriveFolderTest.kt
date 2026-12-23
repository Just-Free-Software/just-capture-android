package fyi.justfreesoftware.justcapture

import fyi.justfreesoftware.justcapture.model.RecordingSession
import fyi.justfreesoftware.justcapture.model.UploadStatus
import fyi.justfreesoftware.justcapture.model.VideoChunk
import fyi.justfreesoftware.justcapture.services.DriveException
import fyi.justfreesoftware.justcapture.services.DriveSessionDownloader
import fyi.justfreesoftware.justcapture.services.DriveSessionDownloader.Segment
import fyi.justfreesoftware.justcapture.services.GoogleDriveService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DriveFolderTest {
    private fun localNames(vararg names: String) =
        DriveSessionDownloader.withLocalNames(names.mapIndexed { i, name -> Segment("id$i", name) }).map { it.fileName }

    @Test
    fun sharedFileNamesCannotLeaveTheirFolder() {
        assertEquals(
            listOf("id0.mp4", "id1.mp4", "id2.mp4", "id3.mp4", "id4.mp4", "id5.mp4"),
            localNames("../../sessions.json", "../../x.mp4", "/data/x.mp4", "manifest.json", "..", "a\nb.mp4")
        )
        assertEquals(listOf("id0.mp4"), localNames("x".repeat(300) + ".mp4"))
    }

    @Test
    fun ordinaryNamesAreKeptAndDuplicatesAreNot() {
        assertEquals(
            listOf("chunk_0.mp4", "My clip (1).mp4", "id2.mp4"),
            localNames("chunk_0.mp4", "My clip (1).mp4", "chunk_0.mp4")
        )
    }

    @Test
    fun playlistEntriesThatAreNotIdsAreIgnored() {
        val base = "https://www.googleapis.com/drive/v3/files"
        val playlist = "#EXTM3U\n$base/abc-_1?alt=media\n$base/..?alt=media\n$base/..%2F..%2Fx?alt=media\n"
        assertEquals(listOf("abc-_1"), DriveSessionDownloader.segmentFileIds(playlist))
    }

    @Test
    fun deletedOrInaccessibleFoldersAreReplaced() {
        fun accepts(status: Int, body: String) = GoogleDriveService.folderAcceptsFiles(status, body)
        fun error(reason: String) = """{"error":{"errors":[{"reason":"$reason"}]}}"""
        assertTrue(accepts(200, """{"trashed":false,"capabilities":{"canAddChildren":true}}"""))
        assertFalse(accepts(200, """{"trashed":true,"capabilities":{"canAddChildren":true}}"""))
        assertFalse(accepts(200, """{"trashed":false,"capabilities":{"canAddChildren":false}}"""))
        assertFalse(accepts(404, error("notFound")))
        assertFalse(accepts(403, error("appNotAuthorizedToFile")))
        // A folder must never be replaced just because Drive is having trouble.
        for ((status, reason) in listOf(403 to "userRateLimitExceeded", 401 to "authError", 503 to "backendError")) {
            assertThrows(DriveException.UploadFailed::class.java) { accepts(status, error(reason)) }
        }
    }

    @Test
    fun forgettingAFolderKeepsClipsButNotTheirLinks() {
        val session = RecordingSession(
            id = "s",
            startEpochMs = 0,
            driveFolderId = "old",
            driveFolderLink = "link",
            driveFolderShared = true,
            playlistFileId = "p",
            chunks = listOf(
                VideoChunk("a", 0, "/x/chunk_0.mp4", 0, status = UploadStatus.UPLOADED, driveFileId = "f"),
                VideoChunk("b", 1, "/x/chunk_1.mp4", 0, uploadSessionUrl = "u")
            )
        )
        val forgotten = session.withoutDriveFolder()
        assertNull(forgotten.driveFolderId)
        assertNull(forgotten.driveFolderLink)
        assertNull(forgotten.playlistFileId)
        // Someone has the old link, so the new folder is owed sharing too.
        assertEquals(false, forgotten.driveFolderShared)
        assertNull(session.copy(driveFolderShared = null).withoutDriveFolder().driveFolderShared)
        assertEquals(UploadStatus.UPLOADED, forgotten.chunks[0].status)
        assertNull(forgotten.chunks[0].driveFileId)
        assertNull(forgotten.chunks[1].uploadSessionUrl)
    }
}
