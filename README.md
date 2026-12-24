# llazyrinVPN — Official Android Client Distribution (Open-Core)

This repository publishes **official signed APK releases**, **release metadata** (`version.json`),
**verified public node pools** (`assets/`), and a **non-core UI/model transparency shell** (`src/`).

## Proprietary Engine Notice

The core networking engine — including anti-DPI probing, multi-stage pool routing, adaptive failover,
runtime integrity attestation, authentication proxy, and encrypted shared-config cryptography — is
**proprietary and closed-source** (see [LICENSE](LICENSE)).

Official Android releases are compiled, shrunk, and obfuscated with **R8** and signed using our
production keystore. See [SECURITY.md](SECURITY.md) for certificate SHA-256 verification.

## Official Downloads

- Website: https://llazyrin.online
- GitHub Releases: https://github.com/yukeme/llazyrin-freevpn-android/releases
- Current manifest: [`version.json`](version.json)
