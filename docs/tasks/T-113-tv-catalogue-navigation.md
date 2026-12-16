# T-113 TV catalogue navigation

Repeat visits to large catalogues and focus changes during playback should keep the remote responsive.

## Changes and acceptance

- HomeScreen, ParentalLogic and CategoriesScreen reuse unchanged movie inputs, including when parental filtering removed no titles. Holiday matching in SeasonLogic checks a shared group name once. Changing the playlist, privacy settings, quality grouping or known holiday metadata invalidates the relevant category data. Folder grouping and the seasonal scan run off the UI thread. A page retains up to four recent grouped card lists.
- Billboard, DevicePerf and TrailerPreview use a single banner layer and static video edge gradients on televisions in the low or medium memory tier in Automatic mode and on devices in Weak mode. Strong mode retains animated title transitions when motion is enabled.
- Filmweb and FilmwebPreview read persisted ratings off the UI thread. DetailScreen defers cast, recommendations and collection matching until the full detail view opens. CreditsLogic skips the catalogue index for empty recommendations.
- Opening a category, switching tabs and moving the focus during playback should keep the interface responsive. A first visit can still involve grouping a whole catalogue. Cache entries are bounded and are cleared by the existing memory trim.

## Verification

924 JVM tests passed, including new cases for parental filtering, the seasonal scan, device modes and empty recommendation inputs. The Android TV API 34 emulator had four cores and 2 GiB RAM. A local fixture supplied 10,129 channels, 70,870 movies, 21,353 series and six programme entries per channel.

Six Movies/TV round trips and 144 remote Down presses completed in each build. Sampled PSS was 200 MiB median and 310 MiB maximum on build 41, and 208 MiB median and 283 MiB maximum in the candidate. Frame p95 was 48 ms and 32 ms respectively. These are samples from a single run per build. The process survived both runs.

A five-visit UI test waited for a specific movie in the provider folder. Build 41 showed it in 1.83–1.90 s. The candidate took 1.75 s on its first visit and 0.35–0.38 s on four returns. A final comparison after reinstalling over the same saved library timed four TV-to-Movies returns to an actual poster. Build 41 took 3.24, 1.19, 0.57 and 0.45 s. The candidate took 0.59, 0.52, 0.64 and 0.63 s. In that run the first category visit took 1.83 s and subsequent ones took 0.29–0.40 s. All 109 registered code markers matched.

A separate measurement build supplied local artwork, ratings and a generated VP8 trailer to the cinema browser. During three playing previews, the Right key transferred focus to the next poster in 2–4 ms and the old preview received its stop call in 14–21 ms. These are focus and stop-call timestamps. The release contains no test titles or local media endpoints.

Physical TV hardware and external video services were not tested. See B-060 in the behaviour register.
