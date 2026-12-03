package fyi.justfreesoftware.justcapture.config

import fyi.justfreesoftware.justcapture.BuildConfig

object AppConfig {
    const val PROFILE_SCOPE = "https://www.googleapis.com/auth/userinfo.profile"

    // There's no client ID here: Google Play services matches the app to its
    // Android OAuth client by package name and signing certificate.
    val OAUTH_SCOPES = listOf(
        "https://www.googleapis.com/auth/drive.file",
        "https://www.googleapis.com/auth/gmail.send",
        "https://www.googleapis.com/auth/userinfo.email",
        // For the name in the notification subject, as on iOS.
        PROFILE_SCOPE
    )

    /** Sign-in fails if the user unticks either of these on the consent screen. */
    val REQUIRED_SCOPES = setOf(
        "https://www.googleapis.com/auth/drive.file",
        "https://www.googleapis.com/auth/gmail.send"
    )

    /**
     * Google Cloud API key used to read folders other people shared as
     * "anyone with the link". Restrict it to the Drive API and this app's
     * package + signing certificate in Cloud Console; it ships in the app,
     * so treat it as public. Set as `DRIVE_API_KEY` in `local.properties`,
     * which isn't committed.
     */
    val DRIVE_API_KEY: String = BuildConfig.DRIVE_API_KEY

    const val USER_INFO_ENDPOINT = "https://www.googleapis.com/oauth2/v2/userinfo"

    const val DEFAULT_CHUNK_DURATION_SEC = 10.0
    const val MAX_CONCURRENT_UPLOADS = 2
    const val VIDEO_WIDTH = 1920
    const val VIDEO_HEIGHT = 1080

    // ~6 Mbps 1080p; used until real chunk data is available
    const val ESTIMATED_VIDEO_BYTES_PER_SEC = 750_000.0

    /** Linked from Settings and notification emails. */
    const val HOMEPAGE_URL = "https://justfreesoftware.fyi/just-capture/info"
    const val PRIVACY_POLICY_URL = "https://justfreesoftware.fyi/just-capture/privacy-policy"
    const val TERMS_URL = "https://justfreesoftware.fyi/just-capture/terms"
}
