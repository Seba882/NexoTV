# T-108 XMLTV memory retry

- Goal: recover the full guide automatically after an import shortened by the heap guard.
- File: `Epg.kt`.
- Acceptance: only a shortened import schedules the retry. Check heap usage at one-minute intervals for up to three minutes and make at most one retry if usage is below 60% of the app heap. Keep the current guide during a retry and after a failed or shortened retry. A newer load supersedes the pending retry.
- Risks: a device still under memory pressure may continue using the shortened guide. The initial import is available while the recovery runs.
- Documentation: changelog and B-053.
- Status: implemented locally. Physical-device validation under memory pressure is pending.
