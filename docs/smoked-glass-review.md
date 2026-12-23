# Glass panels: release review

## Reproduce the review

From an isolated checkout with the usual Ghostly build prerequisites:

```text
gradlew :shared:jvmTest --tests "app.ghostly.ui.LakeGlassOpticsTest" --tests "app.ghostly.ui.SmokedPlateTest" --tests "app.ghostly.ui.HoverRenderingEquivalenceTest" --tests "app.ghostly.ui.ExtraProxyPolicyControlsTest"
gradlew :shared:compileAndroidMain :desktopApp:shots -Ponly=glass-qa -Psky=23:00
gradlew :desktopApp:shots -Ponly=desktop-home,desktop-servers,desktop-settings -Psky=18:15
```

The shot task renders GhostlyApp in an ImageComposeScene with a temporary store, sample servers and a simulated VPN. It does not open a window or attach to a running instance. Compare the same renderer, dimensions, sky, tab, state and density before/after. The extended QA set uses reduced motion for settled screens. The default shots and performancePreview are unchanged.

- `desktopApp/build/shots/glass-*.png`: Home, Settings, Servers and local proxies, disconnected and connected, at 100% and 150%. The extra-proxy fixture asserts that its own extra SOCKS port is in the viewport.
- `shared/build/reports/smoked-glass/optics-detail.png`: a real, high-contrast source stripe under a pane. Tests measure the band bending by more than two pixels towards the rim, spreading into the area outside its original sharp edge, and remaining sharp outside the pane.
- `shared/build/reports/smoked-glass/proxy-modal-*.png`: an offscreen **content fixture**, not an operating-system capture. It renders a port field and the actual auto-proxy controls in the fallback material.
- Checks cover both palettes, quiet text/status contrast on the real material over a white scene and over four synthetic backgrounds on the fallback. They are not a blanket claim about every label outdoors or every transient overlay.

## Drawing path and guardrails

Only NightScene is recorded, once at its actual viewport size. A shared small graphics layer applies blur and highlight compression without reading pixels back into a bitmap. It advances with the scene clock. A common mask gathers the pane outlines. Desktop applies one native Skia backdrop filter to the scene already drawn, without replaying it for each pane. Android draws one shared blurred scene layer, with AGSL refraction on Android 13+. Text and controls are drawn afterwards. Older Android retains the live blurred material without runtime refraction. Popups map their geometry into the app-owned scene, never capture other windows.

One or eight panes share the same source frame. Frozen scenes do not produce new optical frames. Pixel inspection in tests may explicitly snapshot a layer; production rendering does not. Timing reports measure frame-clock intervals, not hardware presentation or phone performance.

Use `-Dghostly.perf.glassVerify=true` on the desktop preview to print one local `GLASS_SAMPLER first textured pane` line (with sampler dimensions) after an actual textured draw. It is not a timer or per-frame log, and by default prints nothing.

Windows Home scenario, OpenGL, identical 1164x741 viewport and nonfocusable placement: old 240 ms sampler mean 11.90 ms / p95 18.25 ms; live native backdrop mean 11.73 ms / p95 16.39 ms, zero intervals over 50 ms in either 15-second sample after warmup. These are frame-clock intervals on the current PC, not phone or hardware presentation measurements.
