# T-103 Channel guide and movie navigation

Three issues affected remote navigation on TV. The in-player channel row could display its provider category while the detail panel already knew the current programme. Returning to Movies could leave only row headings visible while grouping ran again. Moving to the next movie discarded the playing trailer's WebView on the UI thread.

The channel row and detail panel now share the selected programme. `LiveNow.kt` and `PlayerLive.kt` use the short guide, available XMLTV data and other quality variants. `Epg.kt` reads a provider table when needed and `XtreamGuidePreview.kt` retains at most eight entries from it. Check a current title, a future-only listing and an empty schedule.

`HomeScreen.kt`, `MovieShelfCache.kt` and `VodBundle.kt` prepare the first provider shelf before the rankings, then reuse bounded movie previews in the same session. The full category remains available through Show all. The cache distinguishes playlist selections, profile, private categories, parental settings and metadata. A playlist refresh or a memory trim can make the next visit cost more.

`TrailerPreview.kt` reuses one player beneath the activity. Selection changes in `Billboard.kt` and `BrowseScreen.kt` stop the previous media immediately. Changing titles and leaving the app were exercised with local playable video on Android TV. Physical Fire TV timing, the user's provider and external video playback were not measured.

## Android TV results

With the Weak device profile and eight provider categories, the emulator showed the first movie card after 0.69–0.74 s with 12,000 unique synthetic films and 1.28–1.36 s with 50,000. The previous build took 1.79 s and 5.10 s in one run per size. Across eight return visits per size in the updated build, the median was 0.34 s for 12,000 and 0.39 s for 50,000. Each measurement started at Movies selection after Live TV loaded the playlist. The fixtures had no network artwork. Category counts were checked separately.

In the Polsat Box lineup the emulator showed the same current title under Polsat Cafe and in the detail panel. TVN 7 and Polsat Play showed their current programmes without receiving focus. Two Right presses during trailer playback changed the selected card in 21 ms and 23 ms.

The debug APK built, all 906 JVM tests passed and all 92 behaviour markers were present. See [B-046 through B-048 in the behaviour register](../BEHAVIOUR-REGISTER.md) for test steps.
