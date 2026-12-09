# T-106 Large library benchmark and guide grouping

The Android TV fixture contains 10,129 live entries with quality variants, 70,870 movies and 21,353 series. The reported provider counts sum to 102,352. Its saved-list diagnostic showed 102,332 items. This test models the catalogue after filtering, with local playlist and EPG responses and no remote artwork or real streams. Android's cache logs confirmed all three fixture counts.

Both versions were built in an isolated checkout. The Android TV 1080p emulator used four virtual cores, 2 GB of configured RAM and a 192 MB managed-heap growth limit. This matches the Shield TV tube's core count and RAM capacity. The Weak device app setting was also tested as a lower-load configuration for Fire TV Stick 4K. The emulator CPU, GPU, Android image and network differ from both devices.

The earlier guide calculated each visible category's grouped channel count during composition. The guide now prepares the selected list on a background dispatcher and reuses completed grouping. Inactive categories show the count when it is available. Quality order, programme lookup and the channel selected on return still use the grouped list.

Three navigation runs per configuration began with a cold process and a populated playlist cache. Each run opened Movies, returned to the guide and returned to Movies. The start time includes UI test polling and invocation overhead. The first movie card measures catalogue availability. It does not measure ranking hydration, network posters or trailer playback. The first script's scroll sample was discarded because its initial tap started the player. Weak-device scroll measurements below were repeated with 22 Down presses and confirmed against later visible channels.

| Median of three runs | Automatic before → after | Weak device before → after |
| --- | ---: | ---: |
| Cold process to first guide channel | 5.06 → 4.84 s | 4.68 → 4.63 s |
| Return from Movies to a guide channel | 1.89 → 1.58 s | 1.51 → 1.17 s |
| First catalogue card in Movies | 0.93 → 0.85 s | 0.87 → 0.85 s |
| Return to a movie card | 0.63 → 0.43 s | 0.18 → 0.19 s |
| Janky frames during confirmed remote scrolling | — | 7.1% → 7.6% |

The return to the guide showed the clearest change. Three additional swipe runs per build in the Weak device setting moved from channel 0 to about channel 55. The median janky-frame share was 2.1% before and 1.5% after. The short swipe and remote samples do not show a consistent difference in scrolling. None of the 12 measured navigation passes crashed. The debug APK built and all 911 unit tests passed. Physical-device playback, memory pressure and provider refresh remain unmeasured.
