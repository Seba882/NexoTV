# T-112 Large library and trailer memory on Android TV

A Shield TV user reported a process exit with signal 9, PSS 517 MiB and RSS 535 MiB. The exit reason does not identify the sender of the signal.

## Scope and acceptance

- Movies and TV can alternate while a large XMLTV feed loads. Guide import and its delayed retry hold only the channels needed for matching. Changed VOD entries can be reclaimed independently.
- Libraries above 25,000 items build the search index when Search opens. The search screen owns that index. Source selection uses the existing cancellable scanner for these libraries. The recommendations cache uses a weak reference to its input catalogue map.
- Rapid preview changes reuse the WebView across the category preview delay. After seven idle seconds the activity releases it. A low-memory notification releases an active preview and closes its visible cutout.
- Source selection on a large library performs a background scan for the requested film. Reopening Search may rebuild the index.

Changes cover MainActivity, TrailerPreview, StartupLogic, SearchScreen, Mem, HomeScreen, Playback, PlaylistStore and Epg. Regression checks cover the size boundary, search results and cache lifetime. See behaviour B-059 and the changelog.

## Verification

The debug app built and all 920 JVM tests passed. The behaviour register has 107 matching markers. Inspection of the compiled XMLTV coroutine confirmed that it captures the live channel list.

The Android TV API 34 emulator used four cores and 2 GiB RAM. A local synthetic M3U contained 10,129 channels, 70,870 movies and 21,353 series. The local XMLTV response contained six programmes per channel with descriptions. Each clean install used the same inputs, opened Movies, waited for the catalogue and then made six Movies/TV round trips with 144 Down key presses. Frame timings come from Android gfxinfo. Process PSS was sampled every two seconds and the process ID was checked after each run.

| Build | Frame p95 | Frame p99 | Median sampled PSS (KiB) | Highest sampled PSS (KiB) |
| --- | ---: | ---: | ---: | ---: |
| 36 | 32 ms | 53 ms | 318,401 | 373,893 |
| 40, first run | 40 ms | 85 ms | 209,964 | 315,431 |
| 40, repeat | 40 ms | 65 ms | 211,961 | 280,062 |
| Candidate | 36 ms | 57 ms | 206,665 | 309,039 |

All four runs completed with the same process surviving each run. The high-water samples varied between runs. The emulator also ran a separate instrumentation test against the production preview host with a locally generated VP8 clip. In both builds 40 and the candidate, three clips played and a switch after 6.1 seconds reused the WebView. In build 40 the WebView was still attached after 7.6 seconds idle and after a running-low memory callback during playback. In the candidate it was detached in both cases and the active preview received its stop callback.

Physical Shield hardware, the original provider catalogue and external trailer services were unavailable. To check on the reported device, install the update, open the same lists with previews enabled, alternate Movies and TV and compare the version code and timestamps of any new exit reports.
