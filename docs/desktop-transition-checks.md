# Desktop transition rendering checks

Only the decorative clock of a fully transparent outgoing desktop page is paused. The page stays composed; it receives the live clock immediately if navigation reverses. Keep the existing neutral scale exit: removing it changed disposal timing in an interrupted transition. No blur radius, alpha/scale curve or duration was reduced.

Run the paired headless regression without opening a window or connecting a VPN:

    .\gradlew.bat :shared:jvmTest --tests app.ghostly.ui.DesktopTravelEquivalenceTest --tests app.ghostly.ui.HoverRenderingEquivalenceTest
    .\gradlew.bat :shared:compileAndroidMain

The real Compose raster scene exercises fast reversals, a return while an invisible page is still held, retained page-local edits, logical disposal and captured frames in both motion modes. In this fixed scenario, stock recorded 61 decorative draws while pages were invisible, versus 2 after scoping the clock. Page pixels and lifecycle observations matched.

The enabled button's identity-layer removal produced identical pixels. Across 108 hover frames at densities 1, 1.5 and 2, the cursor-centred gradient cache changed one of 2,410,560 channel samples by one 8-bit code value. A warmed synthetic draw loop for eight moving lights over 100 frames allocated 416,000 JVM-thread bytes with fresh gradients and zero inside the cached draw block on the test machine. That is neither a memory measurement for the whole application nor a desktop FPS benchmark.
