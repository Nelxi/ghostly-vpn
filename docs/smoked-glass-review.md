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

Glass is painted inside each pane's draw operation, under its contents. Desktop applies a native backdrop filter to the application's own canvas. Ancestor clipping, layer opacity and disposal therefore affect glass and controls together. There is no global pane registry or mask that can outlive a hidden panel. Android shares a frame-driven blurred scene layer, replayed only inside actual pane draws, with AGSL refraction on Android 13+. No production bitmap readback or desktop/screen capture is used. Foreground labels and controls are drawn afterwards and remain sharp.

Regression checks cover real refraction, a clipped offscreen card, and a still-attached panel hidden by parent-layer opacity: hiding it must restore the sharp background without a leftover frosted rectangle.

Use `-Dghostly.perf.glassVerify=true` on the desktop preview to print one local `GLASS_SAMPLER first textured pane` line (with sampler dimensions) after an actual textured draw. It is not a timer or per-frame log, and by default prints nothing.

Windows Home scenario, OpenGL, identical 1164x741 viewport and nonfocusable placement: old 240 ms sampler mean 11.90 ms / p95 18.25 ms; live native backdrop mean 11.73 ms / p95 16.39 ms, zero intervals over 50 ms in either 15-second sample after warmup. These are frame-clock intervals on the current PC, not phone or hardware presentation measurements.
