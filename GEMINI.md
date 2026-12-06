# GoblinVPN Android — Agent Guide

## Build & Constraints
- **Build APK**: `python D:\build_b83.py` (outputs `dist\llazyrinVPN_v3.1.1_b83.apk`)
- **Release Strategy**: Release **patches** (`v3.1.x` / incremental `versionCode`) rather than jumping major/minor versions unless explicitly requested.
- **Toolchain**: Pure **Java 8** (`javac -encoding UTF-8 -source 8 -target 8`), **minSdk 21**, **NO Gradle**, **NO AndroidX**, **NO Java 9+ APIs** (`List.of`, `var`, `isBlank`, etc.).
- **Node Registry**: `nodes/NodeRegistry.java` (`goblin_node_flags` prefs, ~1ns `isEnabled(NodeId)`, remote overrides via `/heartbeat` `"node_flags"`).

## Node Map (Single-File Patch Targets)
All paths relative to `src/ru/llazyrin/goblinvpn/`:

| `NodeId` | Primary File to Edit |
|---|---|
| `PREDICTIVE_ROUTING` | `net/AutoSwitchEngine.java` |
| `CASCADE_CONFIG_FAILOVER` | `nodes/config/CascadeConfigFailoverNode.java` |
| `SEAMLESS_UPDATE_BANNER` | `net/AppUpdateManager.java` |
| `TELEMETRY_UI` | `nodes/ui/HomeTelemetryNode.java` |
| `LIVE_PING_UI` | `nodes/ui/LivePingNode.java` |
| `SERVER_DISCOVERY` | `nodes/config/ServerPoolUiNode.java` |
| `COMMUNITY_POOL` | `net/CommunityPoolManager.java` |
| `WHITELIST_BYPASS` | `net/WhitelistPoolManager.java` |
| `AD_MONETIZATION` | `ads/AdManager.java` |
| `NOTIFICATION_JOURNAL` | `net/NotificationCenter.java` |
| `AUTH_GATEKEEPER` | `ui/AuthGatekeeperDialog.java` |
| `STARFIELD_FX` | `ui/StarfieldView.java` |

## Google Play Lite Strategy (`com.llazyrin.vpn.lite`)
- **Monetization**: Free + Ads only; **Pro/Premium stays exclusively in the Full APK**.
- **Onboarding**: Guest-first, zero mandatory account/login walls.
- **Compliance**: Prominent Disclosure before `VpnService.prepare()` & telemetry consent; **zero external APK links/OTA self-update** (`REQUEST_INSTALL_PACKAGES` excluded) and **zero external payment/cabinet URLs**.
