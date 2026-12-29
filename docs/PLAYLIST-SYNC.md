# Playlist sync in this fork

Use builds from the `playlist-sync` branch on both devices. Upstream TMPlayer Music 0.2.2
does not read these snapshots. For a build that can sign in, see [Dev setup](../CONTRIBUTING.md#dev-setup).
Use your own Telegram application credentials. Build locally with JDK 21 and Android SDK 37.
On Windows, run `gradlew.bat :app:assembleDebug :desktop:createDistributable`.

## Connect two devices

1. Save a backup on each device first. Sign in to the same Telegram account in both apps.
   Choose the chats containing your audio separately on each device.
2. On the first device, open Settings and enable **Sync playlists and favourites**.
   If no channel is found, select **Create private channel** once. Wait for **Up to date**.
3. Enable the same switch on the second device. If the channel has not appeared yet,
   choose **Sync now** after Telegram connects. Do not create a second channel.
4. Only indexed songs appear in the lists. Missing entries are retained until their chat
   is selected and scanned. Existing independent playlists keep separate identities even
   when their names match.

Switching off stops the worker on that device. The channel and local playlists stay in
place. Turning sync back on merges changes made in the meantime, including deletions.

## What is shared

The private, muted, archived channel **TMPlayer Music Sync** contains compressed documents.
They include playlist names, membership and order, favourite timestamps, track identifiers
(chat and message IDs), matching keys that may contain artist and title, and change versions.
No audio, covers, play counts, queue, listening positions, preferences or chat selections
are uploaded by this feature. This is Telegram cloud storage, not a secret chat.
Never add other people, publish the channel, change its description or enable auto-delete.
The app checks ownership, subscriber count and privacy before publishing. Old documents
remain in the channel, including earlier versions of deleted entries.

Each device compares its local lists to the last merged state in its own SQLite database.
It uploads a full compressed snapshot only when needed. Offline edits survive restart.
The worker runs on connection, edits, incoming posts, foreground and manual refresh.
It does not run a separate always-on Android service.

Concurrent changes to different tracks merge. Concurrent changes to the same field use
a logical version and a random tie breaker. Playlist deletion wins over stale edits.
When two devices reorder simultaneously, one order wins and any other added tracks
are appended. A post records the last Telegram message it included so concurrent posts
can be merged without downloading every past snapshot.

The app rejects unreadable snapshots, wrong accounts and oversized transfers.
The document limit is 4 MiB compressed and 12 MiB uncompressed. Deleted references
are retained to prevent stale devices from reviving removed items. Keep independent
backups. If sync reports an error, check connectivity, free space and channel privacy,
then select **Sync now**.

## Verification

Run `gradlew.bat :core:jvmTest :desktop:compileKotlin :app:compileDebugKotlin`.
For a live check, create a test playlist on Windows, favourite a track, then rename and
reorder on Android. Check both devices after closing and reopening the apps.
Disconnect one, edit different tracks on both, reconnect and check the merged list.
Confirm a seek on either device leaves the other device's playback position unchanged.
