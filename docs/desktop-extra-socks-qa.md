# Windows extra SOCKS5 failover: local acceptance

This opt-in per-listener mode runs only with Windows/Xray on loopback. Existing extra proxies remain manual. The selected subscription, exit country and connection type constrain eligible servers; an unknown/unsupported endpoint or an empty eligible pool is not permission to fall back to the primary route. New routes added by a subscription are not used until installed by a later core generation. Ordinary failover changes new connections without restarting the main child process.

## Run with no production tunnel or external services

Use JDK 21, the Gradle wrapper, and the project's pinned Windows Xray binary (26.9.9 for this revision). Set `GHOSTLY_TEST_XRAY` to the absolute path of a verified local copy; a missing environment variable skips the real-core test. Do not start the installed Ghostly application or call `DesktopXrayBackend.connect()` as test setup: those paths may update the system proxy or manage a TUN device. No screenshots or visible windows are required.

```powershell
.\gradlew.bat --offline --max-workers=2 :shared:jvmTest --tests 'app.ghostly.core.Extra*' --tests 'app.ghostly.ui.ExtraProxyPolicyControlsTest' --tests 'app.ghostly.i18n.*' :shared:compileAndroidMain :desktopApp:test --tests 'app.ghostly.desktop.ExtraSocks*' -x :desktopApp:fetchXrayCore -x :desktopApp:fetchMihomoCore
python i18n/check.py
```

Require `ExtraSocksRealCoreTest.onePinnedCoreRoutesTcpUdpAndProbesAndRevokes` to have actually executed with **zero skips**, not just a successful build. The fixture starts one fresh child from the chosen executable, binds ephemeral local ports, generates its own test credentials, and exchanges route-specific markers over loopback. It never uses real subscriptions, VPN keys, a TUN device, the user's listeners, firewall settings or public probe URLs.

- A/B simultaneously return different markers. After a selection change, a new TCP flow uses the new winner while an existing allowed flow continues on its original server. A separate main flow also survives. TCP half-close, stable listener port and authenticated and unauthenticated configurations are covered.
- UDP must receive the expected routed response, not merely complete the SOCKS handshake. Closing the controlling TCP association stops later replies. The direct-destination guard must receive **zero** messages.
- Removing authorisation closes the stale flow; stale generation/revision requests cannot reopen it. The fixture covers cancellation/failure of a per-candidate probe, child termination and port reuse with different credentials.
- Independent policy tests cover retaining a healthy selection, backoff/recovery, immediate removal of a changed server, additions deferred until a new core generation, ambiguous IDs and a manual configuration surviving persistence.

This tests application-level route isolation, not Windows firewall policy, production TUN operation, Android runtime, or a full path to an external provider. The Android goal here is shared compilation; no Windows-only failover functionality is claimed on other platforms.
