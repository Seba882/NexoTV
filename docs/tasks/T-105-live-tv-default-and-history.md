# T-105 Live TV default list and channel history

The standalone guide's view settings let each profile set its starting list. The choice uses the category key, so renaming an own list retains it. Deleting the selected own list clears the preference. If the selected list is temporarily unavailable, the guide opens All channels. Returning directly from playback restores the list used to start playback.

Recently watched is available in the guide, the full channel list and the player channel drawer. It uses the profile's existing watch history and resolves up to 24 visible live channels in playback order. Filtering respects the available channel source and excludes hidden groups. The history lookup stores only matching items.

The supplied diagnostics reported 102,332 items in the saved catalogue. The provider refresh reported 10,129 live channels, 70,870 movies and 21,353 series. The saved file read was 822 ms, followed by 4,502 ms to prepare and show the saved list. The recorded Live TV tab opens were 2,714 ms and 1,669 ms. These measurements establish the size and baseline of the user's catalogue. They do not identify a crash.

The debug APK built and 910 unit tests passed. On an Android TV emulator, Polsat Box lineup and Recently watched each survived a process restart as the default. Two played channels appeared latest first in the guide. Playback started from Recently watched opened its drawer in that list and returned to the same guide category. See B-050 in the [behaviour register](../BEHAVIOUR-REGISTER.md).
