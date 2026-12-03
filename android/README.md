# Just Capture (Android)

Android version of the iOS app Just Capture: continuous video recording that
backs every clip up to your Google Drive as it's recorded, and emails the
people you choose a link to watch.

Package: `fyi.justfreesoftware.justcapture`

## Features

- **Record** — gapless chunked recording (10/30/60 s clips) on Camera2 with
  one continuous H.264 + AAC encoder; clips are cut on keyframes into
  standalone MP4s, so no footage is lost between them. "Send clip now" ends
  the current clip early. Torch, camera flip, readiness pills (contacts,
  Drive space, phone space, location), and banners for anything that would
  stop footage from reaching your contacts. The screen stays on while
  recording, and recording continues while you use the other tabs.
- **Uploads** — each clip uploads to a per-session Drive folder (resumable,
  two at a time, retried with backoff), and a `playlist.m3u8` lists the clips
  in order. A retry continues the same Drive upload where it stopped, and
  being offline doesn't use up a clip's retries. Folders stay private, and
  are set to "anyone with the link" only when an email is queued for that
  recording. Retries back off from 5 s to every 20 min and never give up;
  after 10 failed tries a clip or email shows as "Still trying" with its last
  error and a Retry button. If Drive fills up, clips wait on the phone and one
  shared check on the same schedule tells them when they fit.
- **In the background** — after you leave the app, a WorkManager job brings
  it back when there's a connection to finish uploads and emails. Finished
  clips that a crash left unlisted are picked up at the next launch.
- **Location** — with "Save location" on, location runs while recording and a
  point is saved at the start and at the end of each clip, on the phone and in
  `location.txt` in the Drive folder. Each line states its accuracy or that
  it's a last known position, and fixes rougher than 100 m show only the
  general area. With it off, no location is fetched at all.
- **Notification emails** — sent through Gmail when recording starts, with the
  start time, address, map link and Drive link. Queued on disk and retried;
  if the folder link wasn't ready, a follow-up email sends it. A second
  email goes out when Drive has under 1 GB left mid-recording, or is full.
- **My Clips** — sessions with upload status, a clip grid with thumbnails,
  retry, the starting location, open in Drive, play the whole session back
  (from the clips still on the phone, downloading only missing ones) with
  the saved location trail on a map, and the notification email outbox.
- **Watch** — paste a Drive folder link someone shared with you to download
  and play it back to back; saved folders show when new clips have arrived.
- **Settings** — clip length, save location, recipients (with a test email), email subject
  and message, Drive and phone storage.

Storage layout (app-private files): `recordings/<sessionId>/chunk_N.mp4`,
`sessions.json`, `email_jobs.json`, `shared-folders.json`, and downloaded
shared folders under `SharedFolders/`.

## Build & run

Requires the Android SDK and JDK 17+ (Android Studio's bundled JBR works):

```
cd android
./gradlew assembleDebug
./gradlew installDebug
```

Unit tests cover the location trail and need no device:

```
./gradlew testDebugUnitTest
```

The recorder has an instrumented test that records on the device's camera
(an emulator with a virtual-scene camera works) and checks every clip:

```
./gradlew connectedDebugAndroidTest
```

## Google Cloud setup

- **Sign-in** uses Google Play services' `AuthorizationClient`, which matches
  the app to an **Android** OAuth client by package name and signing
  certificate, so there's no client ID in the code. The Cloud project needs an
  Android OAuth client for `fyi.justfreesoftware.justcapture` for each key that
  signs a build: your debug key (`./gradlew signingReport` prints its SHA-1),
  your upload or release key, and, once the app is on Google Play, Play's app
  signing key (Play Console → Test and release → App integrity). A build
  signed with an unregistered key fails to sign in, and Logcat shows a
  `DEVELOPER_ERROR` from `GoogleAuthManager`.
- **API keys** are read from `android/local.properties`, which isn't
  committed, and put into the build. Create it with:

  ```
  DRIVE_API_KEY=your-drive-key
  MAPS_API_KEY=your-maps-key
  ```

  Both ship inside the app, so treat them as public and restrict them in
  Cloud Console (APIs & Services → Credentials). Either can be left empty:
  without `DRIVE_API_KEY` the Watch tab can't open shared links, and without
  `MAPS_API_KEY` the location card shows its list of points but no map.
- **`DRIVE_API_KEY`** reads shared folders anonymously in the Watch tab.
  Restrict it to the **Google Drive API** only. Requests send
  `X-Android-Package` and `X-Android-Cert`, so also add an Android app
  restriction for `fyi.justfreesoftware.justcapture` with your signing
  certificate's SHA-1 (debug and release), or the Watch tab reports that
  Google rejected the key.
- **`MAPS_API_KEY`** draws the route map in the location card. Use a separate
  key, restricted to **Maps SDK for Android** only, plus the same Android app
  restriction. Map loads in the Maps SDK for Android have no charge, but the
  project needs a billing account; a small budget alert is worth setting.
