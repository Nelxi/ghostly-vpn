# Desktop rendering checks

The scene, particles, reflections, blur and page-transition curves are retained. Desktop ambient motion
follows display frames instead of a free-running 16 ms timer; hidden/minimized windows still stop it.
Android keeps its existing ambient rate policy.

The small aurora surface is now a Compose-owned graphics layer. Independent gradient strips are batched
into a textured triangle mesh per curtain, including their existing heights, colors and opacity. The
same surface is reused for the reflection. This removes software-bitmap painting and bitmap replacement
on every camera-size change. These changes are shared with Android.

Windows defaults to Skiko OpenGL and a 128 MiB GPU resource cache. Explicit `skiko.renderApi` and
`skiko.gpu.resourceCacheLimit` overrides are respected, and Skiko keeps its renderer fallback mechanism.
This changes neither the VPN cores nor Swing's rendering backend.

Tray and second-instance activation now share the same restore path, including an already-visible window
behind other windows. IPC activation is dispatched onto the AWT event thread. Quit disconnects outside
that thread so it can continue processing window/tray events.

Restore handling and ambient visibility tracking live in the application composition. A hidden
window's content recomposer is paused, so activation inside that content cannot reliably unhide it.
Restoring also must not wait for a frame from the hidden window. `ComposeWindowActivationTest` uses
a real Compose window and checks repeated hiding/restoring, resumed content drawing and minimizing.

## Reproduce

```powershell
.\gradlew.bat :desktopApp:performancePreview -PperfJfr=C:/Temp/ghostly.jfr -PperfOutput=C:/Temp/ghostly-perf
.\gradlew.bat :desktopApp:performancePreview -PperfSeconds=0
```

The first command opens a real GPU window, warms up for five seconds and samples frame-clock intervals
for the rest of a 25-second run. It cycles Home, Settings and Servers every two seconds at a fixed
night sky, using fake profiles and VPN state in a temporary directory. It writes `frames.txt`, not a
screenshot. The second command stays open for manual navigation until closed. Neither command uses
the running VPN or its stored profiles. `-PperfApi=DIRECT3D` overrides the renderer for comparison.

To keep the chat usable during an automated run, use `-PperfFocusable=false -PperfPosition=top-right`
(or `top-left`). Leave the preview visible, not minimized or covered. The default viewport remains
1180 × 780 dp. Compare both builds under the same focus, placement, size and monitor conditions.
The report samples only the preview's focus, showing, minimized, and client-size state twice per
second. It cannot detect occlusion or tell when a frame actually reaches the display.

Choose `-PperfScenario=home` or `servers` to hold one live, animated page. `cycle` (the default in
timed runs) mixes stationary periods with page transitions. Compare matching scenarios; this is
not a transition-only measurement. Use `-PperfReducedMotion=true` to seed reduced motion or
`-PperfVpnState=idle` to seed a disconnected test session; neither touches real settings.
Keep JFR runs separate from ordinary timing runs. The preview recorder uses a small allow-list
of CPU samples, allocation samples and GC pause events in its own JVM. Restrict analysis to
`fromEpochMs` through `toEpochMs` in the matching report to exclude startup and warm-up.
`-PperfScreenshot=true` opts into capturing the screen rectangle after timing. It may include
overlapping windows, so leave this off on a working desktop.

## Observations on 2026-11-28

Owner's Windows 11 desktop: i5-12400F, RTX 5060. The existing Ghostly instance remained running.
Measurements are frame-clock intervals, not a hardware presentation trace or an Android measurement.

| Build/run | Frames | Mean ms | P95 ms | P99 ms | Intervals >50 ms | Process CPU seconds |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Original, Direct3D, JFR | 1075 | 18.60 | 65.44 | 122.27 | 93 | 26.14 |
| Patched, OpenGL, JFR | 1284 | 15.56 | 43.80 | 64.21 | 42 | 22.13 |
| Patched, OpenGL, repeat with JFR | 1292 | 15.47 | 39.37 | 66.51 | 33 | 21.45 |
| Patched, OpenGL, without JFR | 1391 | 14.36 | 38.94 | 50.25 | 16 | 21.09 |

There are still long frames. These runs establish a reduction in stalls and CPU time on this machine,
not perfect smoothness on every computer. The uninstrumented run is listed separately because recorder
overhead affects the comparison. The GPU cache budget is not a cap on total process memory.

The owner's existing crash logs show native allocation failures under system-wide commit exhaustion;
one reports only 5 MiB of remaining page-file-backed commit. A separate log shows an AWT native access
violation while processing a display change. The changes here do not establish that either crash class
is eliminated, and there has been no long-duration memory-pressure test.

Validation: 195 JVM tests passed, including repeated hidden/minimized window restoration; shared Android
code compiled; Windows app image built; desktop/mobile scene screenshots inspected. A physical Android
performance run and other GPUs/platforms remain unverified.

## Combined scene, UI and transition check (2026-12-23)

Compared packaged 0.3.78 source `302af9c` (A) with `fd22e2d` (B) on one Windows 11 / RTX 5060 / i5-12400F desktop. Both used the same metrics-only desktop runner, fixed 22:00 full scene, simulated connected UI and Home/Settings/Servers cycle (2 s). The runner classpath selected exactly one pinned shared application JAR from either build; the harness and desktop renderer configuration were unchanged. OpenGL used its existing 64 MiB cache. D was precisely the B JAR with a process-local Direct3D override. No release or system renderer setting changed.

Each application JVM was fresh; 5 s warm-up and ~15 s sampled per run. Order: A1 B1 D1 B2 A2 D2 A3 B3. Actual renderer matched the request in every run; 180 Hz, 1164 x 741 client, density 1, nonfocusable, no capture or JFR. All 238 window samples were showing, none focused/minimized; window size never changed. Occlusion cannot be detected. The table shows medians of the per-run values, not pooled frame percentiles; the last column counts intervals across the entire group.

| Full-scene build / renderer | Runs | Mean ms | P50 ms | P95 ms (run range) | P99 ms | >50 ms / sampled time |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Original / OpenGL | 3 | 15.74 | 11.21 | 44.47 (38.86–50.03) | 66.85 | 102 / 44.99 s |
| Combined / OpenGL | 3 | 13.51 | 11.10 | 38.52 (33.39–43.92) | 55.59 | 77 / 44.98 s |
| Combined / Direct3D | 2 | 13.98 | 7.54 | 54.98 (48.84–61.12) | 96.26 | 125 / 29.81 s |

Typical OpenGL intervals barely changed, but long stalls were less frequent. OpenGL remains the better choice for tail latency on this machine. These are Compose frame-clock intervals from an unfocused synthetic workload, not displayed frames, proof of a minimum FPS, or evidence for integrated GPUs/Android. Slow intervals remain. Combined correctness gates: 41 UI JVM tests (including synthetic pixel/lifecycle checks), shared Android compile, desktop preview compile.

The independently reversible aurora allocation candidate `a17a63d` showed fewer allocation samples but mixed frame pacing. It is **not** in the measured combined build: `fd22e2d` reverts it; `e383675` is the otherwise identical optional source with the change enabled. The rejected exit-lifecycle experiment is not included in either version.

## Rapid interruptions (2026-12-24)

Outgoing pages now retain their own exit clock and direction instead of restarting when another tab
is selected. The incoming page still follows the shared travel clock. This applies to desktop/mobile
tabs and settings subpages. Single-click raster frames match the previous transition, and interrupted
returns preserve local edits and the existing disposal lifecycle. StepClock now accumulates nanoseconds
instead of rounding each frame down to integer milliseconds; its 34 ms stall limit remains unchanged.

Windows retains OpenGL with a bounded 128 MiB reusable GPU cache. Process-local 256 MiB tests brought
no additional improvement; Direct3D had worse tail latency and was rejected. Explicit overrides still win.

Matched visible-window pair: baseline shared module from `2cdf90e`, 64 MiB cache, versus the updated
module and 128 MiB cache. Same runner, simulated connected VPN, fixed 22:00 sky, automatic tab switches
every 200 ms, 180 Hz monitor, 1164 x 741 client, density 1, nonfocusable, always on top. Each run lasted
25 seconds including 5 seconds warm-up; 39 visibility samples per run, no minimizing or size changes.

| Build | Mean ms | P95 ms | P99 ms | Intervals over 50 ms / ~20 s |
| --- | ---: | ---: | ---: | ---: |
| Before | 31.35 | 55.67 | 61.50 | 75 |
| Updated | 26.81 | 49.85 | 56.09 | 33 |

These are frame-clock intervals from a rapid-switch workload, not input-to-presentation latency.
Long frames remain. Earlier unfocused runs without always-on-top placement were variable and are
not used for this pair. No scene FPS cap, bitmap readback, static background or reduced blur was added.

Reproduce the live workload with `:desktopApp:performancePreview -PperfScenario=rapid -PperfSeconds=25
-PperfAlwaysOnTop=true -PperfFocusable=false -PperfPosition=top-right`. `-PperfGpuCache=128M` overrides
only that preview process. The report records both its cache setting and always-on-top status.
