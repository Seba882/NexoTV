# T-102 Live TV and catalogue startup

On devices with large playlists, open Live TV from the already separated live channels. Prepare the base movie and series catalogue before ranking and trend rows. Reuse bounded results during the session and scope background artwork and recommendation lookups to the screens that use them.

In the Weak device profile, skip the optional guide prefetch outside the visible rows and defer the startup movie source index. The player and the visible guide rows still load the sources and programmes they use. The playlist, metadata index and saved XMLTV preview continue to use their existing disk caches.

The debug APK built and all 878 unit tests and 86 behaviour markers passed. On an Android TV emulator with 16 channels and 12,000 movies, the app cold-started in the TV guide, opened Movies and its eight provider categories, then returned to the guide. The in-player guide and playback performance on physical Fire TV hardware remain to be tested. See B-045 in the [behaviour register](../BEHAVIOUR-REGISTER.md).
