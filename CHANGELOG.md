# Changelog

## 0.9.34

- Added optional camera stabilization for live broadcasts, with per-camera support detection and a quick toggle in the camera controls.
- Automatic mode prefers optical stabilization and falls back to electronic stabilization when available; the app reports the selected camera's status.

## 0.1.0 — Initial independent project

- Created the PeerIche Android application with its own package ID and resources.
- Added server selection, Sepia Search, direct PeerTube search, a responsive video grid, local library lists, and basic Media3 playback.
- Added PeerSeek fallback, JoinPeerTube directory discovery, search pagination, and Room/DataStore-backed local state.
- Added adaptive tablet navigation, the Android adaptive/monochrome icon, and Android 12 splash styling.
- Configured KSP Room code generation so the database initializes at runtime.
- Added local channel subscriptions and a public upload feed for followed channels.
- Kept favorite, history, and subscription records for the same video distinct, with a Room migration.
