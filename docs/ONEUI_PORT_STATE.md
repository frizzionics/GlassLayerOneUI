# GlassLayer on One UI 8.5: state of the port

Updated 2026-12-15. Read this first. Every claim is tagged: **verified** means observed on the
device or checked byte-for-byte against the APK; **hypothesis** means inferred, not proven.

## Status
- Notification glass: works (upstream `NotificationGlass`, hooks `NotificationBackgroundView.onDraw`).
- QS glass: **works** behind the tile panel and the tile circles (build 3, screenshot-confirmed 2026-12-14).
  Build 4 adds brightness, volume, media and SIM containers and exact tag matching (written, untested).
- User reports the QS glass is "a bit buggy"; the specific bugs were not yet described. Open items below.

## Device
Galaxy A17 **4G** SM-A175F, MediaTek, One UI 8.5, Android 16, build BP4A.251205.006.A175FXXS7CZI4,
KernelSU + **Vector** (libxposed API 102), not LSPosed. Fork: frizzionics/GlassLayerOneUI (public).
Restarting SystemUI is enough after installing a new APK; no reboot needed. Upstream's RestartGuard
enters safe mode after 5 restarts within 40 s, so do not restart in bursts.

## How the QS glass works (verified)
1. Samsung's QS is **one `AndroidComposeView`** inside `com.android.systemui.qs.QSContainerImpl`
   (view-tree dump). The legacy `qs.tileimpl.*` tile Views exist but are 0x0.
2. A plain View hook on `QSContainerImpl.dispatchDraw` (declared on that class) runs in QS and can
   paint (magenta wash covered lock screen, shade and QS).
3. Geometry comes from Compose's semantics tree by reflection (`ComposeSemantics.kt`):
   `AndroidComposeView.semanticsOwner` (field) -> `getUnmergedRootSemanticsNode()` ->
   `SemanticsNode.getChildren$ui_release(false,false)`, `getBoundsInRoot()`, `getConfig()`, `id` (field);
   `Rect.left/top/right/bottom` are fields (R8 stripped the getters). Names are specific to this build.
4. `QsSemanticGlass.kt` draws glass in that hook *before* children, so Samsung's translucent fills
   draw on top. Bounds are root-relative; offset by `compose.getLocationInWindow - container.getLocationInWindow`.
5. `ComposeLiquidGlass.drawView` keeps ONE rect per view and captures the union of those rects as the
   backdrop. Many pieces on one view would shrink the capture to the last piece, so a final
   **zero-alpha piece covering everything drawn** is issued (the renderer returns early for alpha <= 0).
   Stats showed `panelDrawn=1498/1500` frames, so capture is healthy.
6. Tile circle = the smallest square node (~124 px) below a tile node; a tile = node with `OnClick` and
   `ToggleableState`, sized 0.12-0.4 x root width. Tile glass is clipped to the panel (hidden rows exist in the tree).

### Container tags (verified from dumps; each follows an existing GlassLayer toggle)
| TestTag (after `id/`) | what | surface |
|---|---|---|
| `tile_layout_background` | tile panel (+ circle per tile) | Tiles |
| `BrightBarWithTile` | brightness container | Brightness |
| `VolumeBarWithTile` | volume container | Brightness |
| `media_player_container` | media player | Media |
| `multisim_preferred_bar_container` | SIM bar | Footer |
Slider tracks (tag `slider`, desc "Display brightness"/"Media volume") exist but are not glassed yet.
Corner radii are **estimates**: 28 dp panel, 36 dp (capped at h/2) for the others.

## Method hooks can be silently bypassed by inlining (verified for one method)
`PanelTransitionAnimator.slide` fired 268x while `SecQSPanelComposeAdapter.setSlideFraction`
(14 instructions, final, called by `slide`) fired **0x** with its hook installed. After calling
`XposedInterface.deoptimize(slide)` (the caller) the counts were **228 / 228**. So ART inlined the callee
into its caller; the documented remedy (LSPlant README, libxposed `deoptimize` javadoc) is to deoptimize
the CALLER. Upstream GlassLayer never calls `deoptimize`. *Hypothesis:* this also explains other silent
upstream hooks on tiny Kotlin methods. Not applied anywhere else yet.

## Upstream facts that matter
- `hookMatching` searches `declaredMethods` only: inherited methods are never hooked; subclasses that
  override need their own hook.
- `ModuleMain` installs only in the main `com.android.systemui` process (so `:edgelighting` etc. do not
  report). `HookReporter` keeps the last **80** log lines; module logs appear in GlassLayer's exported
  report, NOT in Vector's log viewer. `systemui.log` in the export is a ~13 s tail, useless for events minutes earlier.
- `.gitignore` ignores `*.md`: add docs with `git add -f`.

## Dead ends (do not repeat)
- Hooks on `TileKt.TileExpandable`, `samsung.quicksetting...QuickTile`, `qs.tileimpl.*.updateColoredBackground`,
  `qs.bar.LargeTileBar.inflateViews`: installed (hook counts matched) but no on-screen effect in 6+ builds.
  For the tiny-method cases inlining is the likely cause; for the big composables the cause is unconfirmed.
- "Report may come from a different process": refuted (`ModuleMain` guard).
- GlassUI (third-party closed-source APK, `AurelioMo/glass-ui`, bundles ColorCC/glasspanel/DynamicIsland):
  replaces the QS panel with its own iOS-style layout; user dislikes it. Facts only were taken from it:
  its hook targets all exist in this SystemUI build; it reads tile state via `QSHost.getTiles()`.
  No code from it may be copied (no license; fork is GPL-3.0).

## Open items / next
1. Get the user's description of the visible bugs (screenshot shows blurry colored blobs inside the glass;
   unknown whether they are real backdrop content or artifacts).
2. Check ghost glass on lock screen and notification-only shade (alpha gating is a guess: product of
   `alpha` from the Compose view up to the container).
3. Confirm corner radii; consider glass for slider tracks and the QS footer buttons.
4. Performance on the A17 (~20 glass pieces per frame) is unmeasured.
5. Consider `deoptimize` for other silent upstream hooks.

## Workflow (agreed with the user)
- Deliver changes as `<topic>-<n>.tar.gz` of changed files relative to the repo root plus a check-and-push
  block; the user pushes. Before delivering: clone the public fork, verify the base blob hashes, dry-run the
  tarball. Deleted files need an explicit `git rm` (tarballs cannot delete).
- Compile check without Gradle: kotlinc 2.4.21 (GitHub release) + android.jar (Sable/android-platforms,
  API 35) + stubs whose signatures are copied from the real source, `-Werror`. Test `ComposeSemantics.kt`
  on the JVM against a fake tree built from the real dump. Not verified this way: real Gradle build, runtime.
