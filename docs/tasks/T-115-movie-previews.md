# T-115 Movie previews, focus and trailer playback

## Behaviour

- Read saved ratings before the network delay. Show an already verified movie match while reading full details. Check the local image cache before delaying a network request.
- Use the existing title-info storage area for successful Filmweb previews and prefetched logo paths. PreviewStore has 512 slots of at most 16 KiB each. Reads require a matching key and a timestamp less than seven days old. A collision can evict an entry. The movie library is never scanned to fill the cache. Images remain in Coil.
- Keep the header mounted while the banner arrives. Keep a focused row in order while all displayed movies still exist unchanged. Apply a new order after leaving the cards. A change of sources, profile or visibility filters invalidates the previous display.
- Raise the active trailer only for the matching item and visible page. Back, OK or a tap restores its previous position. With no playing preview, open the in-app dialog. Only an explicit external action may leave the app.

## Verification

- The Android TV emulator used four cores and 2 GiB of RAM. A separate test build supplied generated titles, a delayed banner, an additional playlist, a memory trim and local preview responses. No fixture code is in the app.
- In the first navigation run, the third card changed from Movie 39998 to Movie 58998 while the banner still showed Movie 39998. After the fix, both showed Movie 39998 across the change from 40,000 to 59,000 titles and the trim. Leaving the cards applied the new order. The header also kept focus while the banner appeared.
- The first visit produced a title search, a rating request and a preview request. After process restart, the same synopsis and score of 8.5 appeared without any of those requests.
- A generated video counter advanced from 43 to 56 to 64 across expansion and Back, then to 77 and 85 across expansion and OK. The highlight stayed on Trailer. With previews disabled the initial manual dialog showed black. Moving the player to a native layer inside the dialog displayed the counter and Back restored the detail page.
- Physical Fire TV and Shield hardware, remote streaming services, audio and real artwork downloads remain untested. See B-061 for device checks.
