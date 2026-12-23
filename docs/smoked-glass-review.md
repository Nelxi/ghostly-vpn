# Smoked glass: release review

## Reproduce the review

From an isolated checkout with the normal Ghostly build prerequisites:

```text
gradlew :shared:jvmTest --tests "app.ghostly.ui.SmokedPlateTest" --tests "app.ghostly.ui.HoverRenderingEquivalenceTest" --tests "app.ghostly.ui.ExtraProxyPolicyControlsTest"
gradlew :shared:compileAndroidMain :desktopApp:shots -Ponly=glass-qa -Psky=23:00
```

The shot task renders GhostlyApp in an ImageComposeScene with a temporary store, sample servers and a simulated VPN. It does not open a window or attach to a running instance. Compare the same renderer, dimensions, sky, tab, state and density before and after the surface change. The QA set uses reduced motion for a settled screen. The default shots and performancePreview are unchanged.

- `desktopApp/build/shots/glass-*.png`: Home, Settings, Servers and local proxies, disconnected and connected, at 100% and 150%. Files are named with the state and density.
- `shared/build/reports/smoked-glass/proxy-modal-*.png`: offscreen **content fixture**, not a capture of an operating-system dialog. It renders a port field and the actual auto-proxy controls in the same modal material in both palettes.
- `SmokedPlateTest` verifies opacity is not faked by an opaque fill, round corners, hover-only edge changes, an invalid field edge, exact frame stability with no input, and dense controls. The numeric checks compare full-opacity label inks against composited surface ramps on black, white, warm and saturated blue, and the status icons against the same ramps. These are not a blanket claim about every label outdoors or every transient overlay.

## Drawing budget

The scene is rendered once as before. Panels use one cached translucent surface brush, the existing shape clip, and a narrow two-tone edge. The bevel suggests optical depth; the renderer neither samples nor physically refracts the underlying scene. There is no per-card effect layer, Gaussian/live backdrop blur, image copy, new frame producer or hover-time gradient allocation. Insets omit the second edge. There is no change to scene animation, geometry, focus or interaction semantics.

A headless pixel test is **not** a GPU frame-rate measurement. For 180 Hz verification, use the isolated procedure in desktop-performance.md with the same renderer, display, window dimensions and motion setting on both revisions. Do not mix the figures with software-rendered screenshot timings.
