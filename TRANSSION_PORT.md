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

- The module now also loads in the launcher and wallpaper processes (`LauncherModule`, packages in
  `META-INF/xposed/scope.list`). HiOS/XOS ship the dock, folders and the lockscreen wallpaper/clock in their own
  APKs, so hooks installed inside SystemUI never reach them. Those processes get the class-agnostic installers
  (`ViewGlassUnderlay`, `ButtonGlass`, `SliderGlass`, `SwitchGlass`) and keep live backdrop capture enabled, unlike
  Settings where it is switched off.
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

## Known conflicts / next work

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
