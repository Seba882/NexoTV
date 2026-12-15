# T-110 TV standby wake and ANR diagnostics

- Goal: distinguish TV standby from Android startup and retain actionable ANR details.
- Files: General, TvWakeStart, SettingsHub, Boomer, SettingsResetLogic, translation dictionaries, Mem and CrashLogTest.
- Acceptance: a separate TV-only setting can open NexoTV if system standby broadcasts reach its running process and the system permits the launch. Existing full startup and reminder handling work independently. Android ANR reports show up to four NexoTV main-thread source locations when available.
- Risks: the remote can turn on only the television panel, and the OS can end the app process or withhold delivery. The app then cannot open by this wake path.
- Documentation: changelog and B-056/B-057.
- Status: Android TV API 34 woke NexoTV when the option and overlay permission were enabled. It stayed in TV Settings after each control with the option off or permission denied. Android blocked the separate full-reboot activity launch on the same emulator. Fire TV and Shield hardware tests are pending.
