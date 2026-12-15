# T-111 Large catalogue stress and live genre performance

- Goal: check a changed playlist refresh and repeated television navigation on a 2 GB Android TV configuration. Reduce avoidable category matching work without changing the genre output.
- Files: HomeScreen, LiveGenre, LiveGenreLogicTest.
- Acceptance: old movie rows remain while the replacement is prepared and all new rows are tied to the new playlist caches. Known channel mappings, multiple regex matches and ordering are unchanged.
- Documentation: changelog and B-058.
- Host benchmark: 10,129 synthetic channels across repeated provider groups. After four warmups, measured 13 alternating fresh list objects per implementation and compared the resulting genre maps and their order. The median went from 167.3 ms to 119.5 ms. Each implementation returned the same results. This measures the classifier on the host JVM.
- Validation: the debug APK built and 917 JVM tests passed. Physical hardware verification is pending.

## App stress on Android TV

The 2 GB, four-core Television_1080p API 34 AVD replayed a 102,352-entry synthetic M3U. After the saved catalogue was visible, the server changed the movie stream IDs and titles of the newest group. The preceding version lost the Movies header once for 556 ms. The candidate kept the header visible and showed the renamed movies after the refresh. The candidate also completed six Movies and guide round trips with 144 Down inputs and retained the same app PID. The TV navigation trace contains 1,079 frames with a 36 ms p95 on this host.

Both versions completed the navigation workload with a 36 ms p95 frame time and an 81 ms p99. End-of-run PSS was 323,590 KiB for the baseline and 332,208 KiB for the candidate. This was a single paired run on an emulator.
