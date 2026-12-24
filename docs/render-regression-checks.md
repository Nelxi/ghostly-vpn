# Live glass and rendering regression checks

Desktop draws the world directly into the scene canvas; inline glass still follows each pane's clip,
opacity and disposal. Its compiled single-pane shader is shared, with independent uniforms per pane.
Scene-to-pane coordinate projection is skipped for inline panes in the same layout root, since the
native canvas already carries that transform. Separate-root popup visibility checks remain in place.
Orbit borders read their clock during drawing. Stage lighting redraws when audio state changes rather
than running another monitor-rate frame coroutine. Animation rates, blur and optical colors are retained.

Validation on Windows, OpenGL:

- 363 shared JVM tests and 26 desktop tests; shared Android compilation passes.
- Recorded versus direct world drawing matches pixel for pixel at densities 1, 1.5 and 2, including glass.
- Moving, scaling, fading and disposed panes match fresh scenes at densities 1 and 1.5; old pane locations
  retain no overlay. Existing ancestor clipping and high-contrast frosting checks also pass.
- Unchanged stage audio causes no additional light draws over 30 frames; new audio changes the light.
- Compiled glass classes are checked for bitmap readback, pixel reads and screen-capture calls.
- The native window activation test completes 20 hide/restore/minimize cycles. It stays above other
  windows without focus so its existing pixel check cannot accidentally sample an occluding application.
- Final live GPU stress run: 30 seconds, tabs interrupted every 200 ms, alternating window sizes every
  800 ms; 31 sampled client-size changes, normal exit, no native crash. This exercises the real scene,
  not the raster test renderer. The stress runner uses temporary profiles and a simulated VPN.

Run the gates:

```powershell
.\gradlew.bat :shared:jvmTest :desktopApp:test :shared:compileAndroidMain
.\gradlew.bat :desktopApp:performancePreview -PperfScenario=stress -PperfSeconds=30 -PperfFocusable=false -PperfPosition=top-right
```

Frame-clock timing runs remain variable and do not establish a substantial overall FPS improvement.
The checks establish reduced redundant work, visual parity in the stated fixtures and successful bounded
GPU lifecycle exercises; they do not establish that every native renderer failure has been eliminated.
