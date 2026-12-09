# T-104 Stable movie rows while metadata loads

On the short recording, Continue watching is already visible while the Popular movies cards appear about six seconds into the clip. On the longer recording, the Detecting genres indicator reaches 100 percent while several rows are still empty. Returning to Movies briefly shows the loading skeleton. The initial timing in T-103 measured the first catalogue card and did not cover ranking rows.

Movies asks for the existing local metadata index when the catalogue opens. The read is coordinated with the classifier through a cancellable lock. Ranking and trending cards are prepared in the same background pass as the corresponding lists. Provider shelves and Recently added can reuse bounded results during metadata updates for the same selection. A poster can use its provider image or title while title information is pending. No persistent data format changed.

Use a large playlist with saved ratings and enough history to show Continue watching and Recently watched. Open Movies, return through Live TV, and check Popular movies and Top rated while genre detection is active. See B-049 in the [behaviour register](../BEHAVIOUR-REGISTER.md). The Shield exit has no device log available and its cause remains open.

On the Android TV emulator with 50,000 synthetic movies and saved ratings, the first Popular movies card took 7.22 s on a fresh app process. Three subsequent visits took 0.29–0.32 s. The test also checked that the ranked card remained visible after it appeared. The first ranking still takes several seconds in this fixture. The debug build and all 908 unit tests passed.
