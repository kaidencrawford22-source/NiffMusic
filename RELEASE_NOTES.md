NiffMusic 1.8.5

A music player built around a dial home, playing YouTube Music, Spotify and your own files.

### New in this build

- **Spotify as a real audio source.** With the on-device Soloist engine enabled and a Soloist key, Spotify rows play Spotify audio through a loopback bridge; without it they still resolve to another source by matching.
- **Play counts and listeners.** Song rows show YouTube Music's play counts, or Spotify's exact ones, and artist pages show subscribers and monthly listeners. Settings, Playback, Play counts chooses the source.
- **Cloud Sync and Backup.** Sync settings, song fixes, playlists and listening with Google Drive, WebDAV or a folder. Each device keeps its own listening data and the totals add all devices up. Transfer your setup to another device on the same Wi-Fi from Settings, Cloud Sync and Backup.
- **Pin Explore categories.** Hold a category to pin it to the top; its menu unpins it or moves it to the front.
- **Tab shortcuts.** Hold a bottom tab: Home offers Speed dials or Explore, Library offers Songs, Artists or Albums.
- **In-app updates.** The update check reads this repository's releases and installs the matching APK.

### Notes

- Sideloaded APK: Android asks once for permission to install updates (Settings, Apps, Special access, Install unknown apps).
- Google Drive sync needs an OAuth client set up for the app; WebDAV and folder sync work as they are.
