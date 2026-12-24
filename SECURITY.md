# Security Policy — llazyrinVPN

## Official Release Verification

Only install APK binaries downloaded from official llazyrinVPN channels:
- Website: https://llazyrin.online
- GitHub Releases: https://github.com/yukeme/llazyrin-freevpn-android/releases

### Official Android Signing Certificate (SHA-256)
```text
04f156e07d3e025be7f6ee0993646b18f85bb6c6736cbbe424af6ba223f968cb
```

Official builds:
- Package name: `ru.llazyrin.goblinvpn`
- Signature schemes: APK Signature Scheme v1, v2, and v3
- Debuggable flag: disabled (`false`)
- Release manifest integrity: SHA-256 + RSA signature verified on-device prior to installation

Repackaged, re-signed, or modified APKs will fail built-in runtime integrity verification and will not establish VPN tunnels or authenticate against official API endpoints.

## Reporting a Vulnerability

Please report security issues responsibly to **contact@llazyrin.online**.
Do not post active exploits, user tokens, or private infrastructure details in public issues.
