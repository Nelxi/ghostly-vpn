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

Only the background painted by NightScene is eligible. On a capture, record the scene at its actual viewport size and display that record. Replay the record into ONE small sampler, at most 360 pixels on the longest side and normally spaced 4.5 dp per texel. Soften it and compress highlights once across the scene. The scene's mutable camera/ghost painter is not run a second time with different dimensions. The small sampler is shared by all panes, not generated per card; its refresh interval is at least 240 ms while the scene clock advances, except on resize. The scene itself, foreground, hover, scroll and transitions have no such cap. No desktop/screen capture or customer data.

A cached 9×9 mesh per pane reads the sampler on a non-uniform refraction field: the edge moves background features farther than the center, with a small tangential bend. Desktop explicitly uses bilinear image sampling rather than coarse bitmap blocks. Tint, status edges, focus and UI content are drawn after sampling, so lettering is not blurred or displaced. Isolated controls or windows without a usable scene/coordinate mapping use a dark, legible fallback. Own popups can map their coordinates into the known scene; this never captures other windows or the UI behind a popup. If a backend cannot supply the bitmap it uses the fallback. Platforms without the shared blur effect still get the low-resolution source and displacement. iOS is not part of this checkout's Android/Desktop release validation.

On a frozen scene no new sampler is produced. One or eight panes share the same count. This is a bounded pixel/readback budget, **not** a GPU frame-rate measurement. For 180 Hz verification use desktop-performance.md with one isolated, non-focusable preview at a time; compare median, p95, p99 and frames over 50 ms under the same renderer, display, window dimensions and motion setting.

Use `-Dghostly.perf.glassVerify=true` on the desktop preview to print one local `GLASS_SAMPLER first textured pane` line (with sampler dimensions) after an actual textured draw. It is not a timer or per-frame log, and by default prints nothing.
