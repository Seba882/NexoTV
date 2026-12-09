# T-107 Polish audio movie filter

- Goal: find movies carrying a Polish audio track independently of their production country.
- Files: `BrowseScreen.kt`, `LangScanLogic.kt`, language dictionaries and `LangScanLogicTest.kt`.
- Acceptance: Polish audio includes original audio, dubbing and voice-over when the stream identifies the track as Polish. A subtitle-only match fails. The existing production country filter and app-language filter remain available.
- Risks: unlabelled tracks and unchecked streams are not confirmed. Checking a large selection takes time because the scanner uses one provider connection.
- Documentation: changelog and B-052.
- Status: implemented locally. Physical-device validation is pending.
