# T-109 Shield catalogue refresh and channel navigation

- Goal: prevent repeated blank movie rows, reduce work while navigating the channel list and improve the process exit report.
- Files: HomeScreen, PlaylistStore, LiveTab, LiveBundle, PlayerLive, LiveNow, Epg, MainActivity, Mem, SettingsHub and CrashLogTest.
- Acceptance: a background refresh for the same selection leaves prepared movie rows visible. Real selection changes invalidate those rows. Large channel lists keep their quality order. Process exit diagnostics distinguish signals from low memory.
- Verification: the debug APK built, 914 JVM tests passed and 102 behaviour markers matched. Physical Shield verification is pending.
- Documentation: changelog and B-054/B-055.
- Risk: Android may omit a process exit reason. The report cannot establish why the Shield stopped if the device has no relevant record.

## Android TV emulator

Used the Television 1080p API 34 AVD with four cores and 2 GB RAM. The synthetic M3U had 10,129 live entries, 70,870 movies and 21,353 series. Compared origin/main f2f0179 with the candidate. After priming each cache, the same server changed the movie stream IDs on refresh. UI Automator sampled the Movies tab every 75 ms for 19 seconds. The baseline lost its catalogue header once for a measured 481 ms. The candidate did not lose it. These are single runs under the same workload.

With grouping enabled, the channel list showed grouped FHD rows and the programme panel followed navigation. A controlled SIGKILL of the emulator test app appeared in Diagnostics as `Android: SIGNALED (9)`. The test does not reproduce or classify the physical Shield exit.
