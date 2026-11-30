# Glass Layer Transsion: port notes

Package / applicationId: `com.miko.glasslayer.transsion`. Hook entry point: `...xposed.ModuleMain` (libxposed API 101+, scope: SystemUI).

The module degrades gracefully: when a hook target does not exist on the device, that installer reports
"no hooks matched" and stays inactive instead of crashing. Open the app, go to Status, request a hook report
and check which mods have hooks > 0.

## Status against TranSystemUI.apk (class and method names checked in dex, behaviour not yet tested on device)

| Status | Mods |
| --- | --- |
| Targets found | BackGesture, BouncerScrim, ChargingRipple, DialogGlass, QsOpenMotion, SliderGlass, UnlockRipple, DisplayRootTracker, DozeTracker, TouchTracker |
| Partly found, needs replacement hooks | QsTileGlass, NotificationGlass, VolumeGlass, VolumePanelGlass, PowerMenuGlass, BouncerGlass, LockscreenClockGlass, LockscreenShortcutGlass, MediaGlass, SwitchGlass, ButtonGlass, ShadeGlass |
| Compose target missing, XOS uses View path | BrightnessGlass, QsFooterGlass, StatusBarChipGlass, TransitionGlass |

## Done in this fork

- The module now also loads in the launcher process (`LauncherModule`, packages in `META-INF/xposed/scope.list`).
  The real package names, read from the shipped APKs, are `com.transsion.launcher3` (XOS Launcher 17.3.0.505),
  `com.transsion.livewallpaper.page` (Wallpapers 1.0.16.344) and `com.transsion.livewallpaper.custompictorial`
  (Custom Pictorial 1.0.16.160). The earlier guesses (`com.transsion.hilauncher`, `com.transsion.wallpaper`, ...)
  matched nothing, so the launcher looked unhooked. Those processes get the class-agnostic installers
  (`ViewGlassUnderlay`, `ButtonGlass`, `SliderGlass`, `SwitchGlass`) and keep live backdrop capture enabled, unlike
  Settings where it is switched off.
- The lockscreen clock is **not** in the wallpaper APKs: the live-wallpaper packages only ship the wallpaper
  catalogue. The clock is `com.transsion.keyguard.clock.ui.KeyguardClockView` (a `RelativeLayout`) inside
  `com.android.systemui` (classes3.dex), created by a `(Context, ClockInfo) -> KeyguardClockView` factory.
  `LockscreenClockGlass` now watches that view from its constructor, so the existing wallpaper-mask glass runs on it.
- `LauncherGlass` (launcher process) draws the two surfaces the user asked for:
  - Dock / dockbar: `com.android.launcher3.TrHotseatBackgroundHelper.drawRoundRect(Canvas, float, int, boolean)`
    paints the pill with `fillPaint` + `borderPaint` instead of a background drawable. The hook clears both colours
    for the duration of the call and draws `ComposeLiquidGlass.drawView` over the helper's own `rectF`, with the
    radius from `getThirdRadius()` clamped to half the short side.
  - Folder: `com.android.launcher3.folder.Folder` overrides `getBackground()` to return its `mBackground`
    `GradientDrawable`, so the open folder panel is attached to `ViewGlassUnderlay` on `onAttachedToWindow` and gets
    the same treatment as a SystemUI card (stock alpha reduced, glass drawn underneath, radius from the drawable).
- `SurfaceProbe` logs the launcher/wallpaper view class names that look like glass surfaces (dock, folder, blur,
  wallpaper, clock, ...) once each. It draws nothing; it exists so the launcher and wallpaper hooks can be pointed
  at the real XOS classes after one run (filter the LSPosed log for `SurfaceProbe`).
- NotificationGlass hooks `TrNotificationBackgroundView.onDraw` as well as the AOSP base class. The XOS subclass
  overrides `onDraw`, so hooking only the base class misses it. A per-thread guard prevents double drawing when the
  override calls super.
- Notification corners: XOS leaves `mCornerRadii` at zero, so the radius is resolved from the background drawable,
  then the row, then the platform `notification_corner_radius` (28dp fallback). Clipped rows keep square edges,
  and a row only keeps a square bottom when the next row in the same container starts where it ends, because XOS
  leaves `mBottomIsRounded` false and trusting it squared the bottom of every card. Clipped rows keep the full card
  shape and are cut by the canvas clip instead of losing their corners, which is what squared the cards behind a stack.
- Notification tint in the shader only replaces the background colour layer. Rows without one keep their stock
  tint through the background alpha; tinting them in the shader too is what made the shade look grey.
- Notification tint is passed into the glass shader instead of being painted as an opaque path on top, which used to
  wash the blur out on light (system) notification surfaces.
- The QS "open animation" mod (QsOpenMotion) was removed, along with its setting, so opening the shade is instant.

## Diagnostics

NotificationGlass logs each distinct event once (hook reached, or the exact reason glass is skipped). Check the hook
report in the app or the LSPosed log, filter "NotificationGlass".

## `1.3.0-transsion.9`

- Dock, root cause found in the launcher dex: `SmoothRoundWidgetLayout` (the `mHotseatBgOverlay` instance) fills its
  own canvas with `getContext().getColor(mDefaultBgColor)` at the start of `dispatchDraw`, then draws its children and
  restores. That fill is what covered the glass, even after the overlay background was hidden by `tintInGlass`. The
  overlay's `dispatchDraw` is now replaced with `ViewGroup.dispatchDraw` (reflection, same instance) while glass is
  available, so the icons still draw and only the stock fill disappears. The stock background is still hidden through
  `ViewGlassUnderlay`. Log: `dock: stock fill skipped on the overlay`.
- Folder: glass is now attached to `Folder.mBackground` (the `FolderPagedView` panel) as well as to `Folder` itself.
- Notification rows in the shade were skipped by their own surface flag: the report shows
  `enabled=false` for `notifications` and `lockscreen_notifications` while heads-up works, i.e. the module is being told
  those two pages are off. The skip line now prints every input (`module`, `notifications`, `headsUp`, `keyguard`,
  `onKeyguard`) so a single log settles it.

## `1.3.0-transsion.10`

Hook positions taken from the launcher-glass module that was hand-written for this ROM (`com.riixuga.launcherglass`,
`1.0`), read back from its dex:

- Dock: the visible pill is `TrHotseat.mHotseatBgOverlay`, a `SmoothRoundWidgetLayout` added under the hotseat. Its
  `draw` only clips and then delegates, and its `dispatchDraw` fills the whole canvas with
  `context.getColor(mDefaultBgColor)` — that fill is what covered the glass. `LauncherGlass` now hooks
  `SmoothRoundWidgetLayout.draw`, and for a view whose parent chain contains `Hotseat` it draws the glass from the
  overlay's own canvas and returns without the stock frame, so no per-frame reflection into `dispatchDraw` is needed
  anymore. Radius comes from `mCornerRadius`, clamped to half the short side. Log: `dock: glass drawn on the hotseat overlay`.
- Dock fallback (`TrHotseatBackgroundHelper.drawRoundRect`) is still hooked for builds without the overlay, and its
  two Paints are cleared while the hotseat owns an overlay so the pill is not painted twice. The hotseat `onDraw`
  hook now only records `mIsSuportBackground` / `mIsSmoothRoundBGSupport` / `mHotseatBgOverlay` for diagnostics.
- Folder icon: `FolderIcon.drawBackground(Canvas)` (inherited by `TrFolderIcon`) is the method that paints the tile's
  preview background. The glass is drawn there over the bounds the preview background reports through `getBounds`,
  and the stock shape is skipped for that frame. `TrFolderIcon.isUnionEnable()` now returns `false` so XOS's own
  union effect does not paint behind the glass. Log: `folder: glass drawn on the folder tile`.
- `TrUnionGaussianBlurHelper.disableCrossWindowBlur(View)` and `disableUnionBlur(View)` are called once per replaced
  view; without that the launcher's own cross-window blur sits behind the glass and reads as a grey panel.
- The open folder panel (`Folder` / `Folder.mBackground`) keeps the underlay attachment from `.9`.

## `1.3.0-transsion.11`

- Folder icon: both the AOSP `FolderIcon` and the XOS `TrFolderIcon` are hooked now (the previous build only hooked the first class that existed, which was the base class, so an overridden `drawBackground` in `TrFolderIcon` never ran). Stock blur helper calls are each wrapped so a missing method cannot abort the others.
- Dock: `underHotseat` now matches the ROM's own check (direct parent class name, walking its superclass chain for `Hotseat`) before falling back to the parent chain, and logs the overlay's parent when it is not a hotseat so a missing dock can be traced.
- (still pending device log) system notifications (flashlight/timer/recorder), stacked hide-content rows and lockscreen media remain stock; notification centre / QS blur reduction and dimming remain via ShadeGlass defaults.

## `1.3.0-transsion.12`

- New slider **Dim background** (Background page, `shade_dim`, 0-100 %, default 25). It is separate from **Scrim tint**:
  Scrim tint scales the AOSP `ScrimController` alpha, which XOS mostly bypasses with its own blur pipeline, so the new dim is
  drawn by the module itself. Two paths, never stacked:
  - `com.transsion.systemui.widget.PanelBlurView.draw` (the XOS panel blur): a black rect is drawn right after the blur, so the
    tiles and notifications on top are not dimmed. Only the instance inside `NotificationShadeWindowView` counts, the
    keyguard-named ones are skipped. The resource entry name is logged once (`ShadeEdgeGlass: PanelBlurView id '...'`).
  - Fallback: a touch-transparent `ShadeEdgeView` (DIM layer) added to `NotificationShadeWindowView` directly above `scrim_behind`.
    It stays quiet for 250 ms after the blur view drew its own dim.
- New **Panel divider** (Background page, `shade_edge`, on by default) with **Divider thickness** (30-200 %, 36 dp at 100 %).
  A top-most `ShadeEdgeView` (EDGE layer) draws a band whose bottom edge sits at `expansion * height`: it grows out of the top
  while the shade opens (wipe in), reverses on close, and fades out over the last 18 % so it leaves the screen instead of
  sticking to the bottom edge. The band is `ComposeLiquidGlass.drawView` (refraction, reflection, rim from the global style,
  top edge open so there is no rim line inside the dimmed area), with a plain gradient + 1.5 dp rim when live glass is off or has
  no frame yet. With the divider off, the dim fades in with the expansion instead of wiping.
- Expansion comes from the `ShadeExpansionChangeEvent(float, boolean, boolean)` constructor. XOS builds that event in
  `ShadeExpansionStateManager.dispatchPanelExpansionChanged` from `max(fraction, ccFraction)`, so it covers both the
  notification centre and the control centre. Hooking the constructor (not the dispatcher) survives R8 inlining.
- Not run on a device. Log lines to check (filter `ShadeEdgeGlass`): `dim layer at child N of M`, `PanelBlurView id '...'`.
  `ShadeEdgeGlass` shows hooks = 3 in Status when all targets matched; fewer means one of the three class names differs.

## `1.3.0-transsion.13`

- Shade opening and closing motion is only the wipe, driven by the expansion and following the divider. Notifications, quick tiles and their category labels do not slide, stagger or fade: every direct child of the shade window (except the overlays, the blur and the status/navigation bars) is clipped with `clipBounds` at the wipe edge, so the content is cut by the same line the blur and dim end at while opening and while closing.
- The stock motion of the content is held at rest while the wipe runs: `View.setTranslationY` / `View.setAlpha` are hooked on `android.view.View` (the shade classes inherit them, so hooking the subclasses attached nothing) and, for the notification stack, the notification rows, `NotificationPanelView`, `TileLayout`, `QSPanel`/`QSContainer`/`QSTile` and the shade `PanelBlurView`, a slide is pinned to translation 0 and a fade to alpha 1. Alpha 0 and a translation of a full height (the stock way of parking the other panel off screen) are left alone. The blur alpha is held at 1, so the blur is wiped away with the divider instead of fading out on close.
- Blur and dim are clipped at the divider edge with rounded bottom corners (the divider band's own radius), so the blur edge curves with the divider. Below the divider the home screen is neither blurred nor dimmed.
- Rest position: the wipe stops at the bottom of the lowest visible notification row (+4 dp). It wipes in on open and back out on close, and the divider band is hidden once the shade is fully open, so it only shows while the wipe runs. With no notification row on screen it falls back to the full height. The position is measured only while the shade is fully open: measuring it during a close followed the rows as they were hidden and made the wipe edge jump to the full height instead of retreating.
- The cut follows the divider's shape, not a straight line: each clipped layer gets a rounded-rect outline (the divider band's radius) through `ViewOutlineProvider` + `clipToOutline`, on top of the `clipBounds` rectangle that guarantees nothing shows past the edge. When a close starts, the shade layers that were on screen are remembered and their alpha/translation are pinned while the shade is still visible, so the stock collapse cannot drop them to alpha 0 before the wipe has eaten them; a panel that was already parked at alpha 0 stays hidden, so the two panels cannot both show.
- The band hangs *below* the wipe edge instead of over the last row, so the content it cuts stays fully visible instead of being washed out under the glass. Its top edge is square and flush with the cut, its bottom corners round.
- The blur of the shade is clipped too: every blur layer found down the window tree (class name contains `Blur`) is cut with the same rounded outline, so the blurred background ends where the divider is. If a build blurs the whole NotificationShade window at the window level (`BlurUtils.applyBlur`) instead of drawing a blur layer, no client-side clip can cut it; the dim below the divider is then what marks the edge.
- Below the divider the background is dimmed progressively: the dim outside the wipe grows with the expansion, so the further down the divider is dragged the darker that area gets, and it disappears once the shade is fully open. Fully open, the dim covers the whole window (the wipe rest position does not leave the bottom brighter).
- Not run on a device. Check the rest position against the last notification row, that the control centre and the notification centre both wipe (and not both show at once), that the cut corners and the blur end on the divider while opening and closing, and the log lines filtered by `ShadeEdgeGlass` (`shade layer wiped with the divider: <class>`, `blur layer wiped with the divider: <class>`, `close wipe holds N shade layer(s)`).

## Shade wipe rework (after `1.3.0-transsion.13`)

Device feedback on `.13`: notifications disappeared after a swipe down and up, grouped (stacked) rows vanished while
opening, the close played a little and then froze the content, the quick tiles still vanished the moment the close
started, the divider was a solid bar, and the blur was still the whole window. Each of those traced back to one cause.

- The `View.setAlpha` / `View.setTranslationY` pinning is gone. Pinning content to `translationY = 0` and `alpha = 1` was
  what fought the stock collapse: the stock moved a row away, the pin pulled it back ("the content reappears and just sits
there"), and the alpha left at 1 stayed stuck after the close. The close now replaces the stock translation of the
  **top-level shade containers only**, with the exact distance the divider travelled (`edge - edgeAtCloseStart`), so the
  content scrolls up with the divider instead of popping away, and the containers are put back at 0 as soon as the shade
  is shut, so nothing stale is left for the next open.
- Alpha is only *floored* at the expansion while the shade closes, for content views that the stock is fading out. It is
  never raised from 0, so collapsed group children and the off-screen panel stay hidden, and the stock's own value is
  restored when the close ends (no stuck alpha, no content lost after a close).
- Clip thresholds are tolerant (`0.002` / `0.995`). A shade that settles at `0.001` or `0.998` no longer stays clipped:
  that is what kept rows hidden after a swipe down-then-up and cut stacked notifications at the bottom.
- The divider band is transparent. `drawFallback` (white gradient + rim) and the glass tint are removed, so the circled
  area shows the background itself; only a 1 dp hairline marks the cut, and the content is clipped at that line, i.e.
  behind the layer.
- Blur below the divider: the XOS blur is applied to the whole `NotificationShade` window by `BlurUtils.applyBlur`, and a
  view clip cannot cut a compositor blur. [ShadeBackdrop] now captures the screen *behind* the shade (all system window
  layers excluded, 0.75 scale, 30 fps) only while the shade is partly open, and the divider layer paints that capture
  back below its edge: above the divider stays blurred, below it the background is sharp and gets the progressive dim.
  Capture stops at rest, and if no frame arrives the stock look is kept.
- Not run on a device. Log lines to check (filter `ShadeEdgeGlass`): `close follows the divider from N px`,
  `shade layer wiped with the divider: <class>`, `blur layer wiped with the divider: <class>`. If the area below the
  divider is still blurred, the capture produced no frame — check `BackdropCapture` / `ScreenCaptureBridge` lines for the
  reason (capture unavailable in this process, or the shade window layer was not excluded).

## Known conflicts / next work

- Launcher status after `1.3.0-transsion.8` (hooks written from the dex, not yet seen on a device). The dex shows
  `TrHotseat.onDraw` -> `super.onDraw` -> `TrHotseatBackgroundHelper.drawRoundRect(canvas, scale, columns, flag)`
  guarded by `mIsSuportBackground`, so the helper path is real. `mHotseatBgOverlay: SmoothRoundWidgetLayout` is a
  second layer that draws after `onDraw` and can bury the glass, so the hotseat is now hooked too: the overlay is
  attached with `tintInGlass` (stock drawable alpha 0, tint inside the shader) whenever it owns a background, and the
  helper path is skipped for that hotseat to avoid drawing the pill twice. The same `tintInGlass` flag is used for
  folders, whose stock `mBackground` GradientDrawable was covering the glass.
- Log line `LauncherGlass dock: supports=.. smoothRound=.. helper=.. overlay=..` reports which dock path this build
  uses; `dock: glass attached on <class>` confirms the overlay took over. If nothing appears, the module is not loaded
  in `com.transsion.launcher3` yet (scope change needs one reboot).
- Launcher hook targets that are still untouched: `TrNewAZCategoryFolderBlurBackgroundController` (all-apps folder
  blur), `com.transsion.launcher3.gaussian.TrGaussianBlurHelper` (launcher's own gaussian blur),
  `com.android.launcher3.popup.PopupBlurHelper` (long-press popup) and `TrWorkSpace`.

- XOS has its own glass/blur pipeline (`DepthUtil`, `TranBlurController`, `PanelBlurView`, and
  `TrNotificationBackgroundView.setLiquidGlassDrawable`). It can overlap with this module's glass on notifications and panels.
- XOS View targets for the rewrites: `BrightnessSliderView` / `TrBrightnessSliderView` / `ToggleSeekBar` (brightness),
  `ChipBackgroundContainer` / `OngoingPrivacyChip` (status bar chips), `TransitionAnimator` /
  `GhostedViewTransitionAnimatorController` (transitions). The QS footer class still has to be located
  (probably under `com.transsion.systemui.controlcenter`).
- Volume: `TrVolumeDialogImpl`; power menu: `TrGlobalActionsDialogLite`.

## Build

Push to GitHub and run the "Build APK" workflow (JDK 21, AGP 9.5, compileSdk 37). Add the `KEYSTORE`,
`KEYSTORE_PASSWORD`, `KEY_ALIAS` and `KEY_PASSWORD` secrets to keep a stable signing key.
