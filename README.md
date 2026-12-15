# FlashCatch: Lightning & Meteor Camera

An Android camera app that watches the sky and saves only the moments that matter: a meteor
streak or a lightning flash. Everything else is thrown away.

## How it works

- The camera records H.264 video continuously, but only the last few seconds stay in memory.
- Every frame is compared, in small 2x2 pixel cells, to a slowly adapting background. Each cell
  learns its own noise level, so faint streaks stand out while twinkling stars and sensor noise don't.
- **Meteor mode** fires on a small bright streak, or on a blob that moves fast in a steady
  direction. Slow movers such as planes and satellites, and whole-sky changes, are ignored.
- **Lightning mode** fires when a large share of the sky brightens at once.
- **Meteor mode** (on phones with RAW output) detects on RAW frames straight from the sensor
  (no smoothing, no 8-bit squeeze) and saves each meteor as a DNG plus a JPEG, with a video clip
  around it. If a phone can't record video alongside RAW, it saves photos only.
- A small brightening of the whole frame (a porch light coming on) is treated as a lighting change,
  not a meteor.
- Planes and satellites: anything seen for over a second moving along one steady straight path is
  skipped, and a meteor trigger is held for a few seconds and cancelled if the object keeps moving
  steadily (a plane that just entered the frame). Meteors are gone within about a second.
- On a trigger it saves a clip from a few seconds before to a few seconds after to
  `Movies/FlashCatch`, plus the brightest frame as a photo in `Pictures/FlashCatch`.
  Triggers that overlap are merged into one clip (60 second cap).

## Controls

| Button | What it does |
| --- | --- |
| ARM / STOP | Start or stop saving triggered clips. The preview runs either way. |
| Mode | Switch between Meteor and Lightning. |
| Save now | Save a clip right now. Handy for testing. |
| Mask | Drag boxes over trees, roofs, or lights so changes there are ignored. Tap a box to remove it. |
| Normal / Red / Dark | Cycles the screen: normal, red night-vision mode, then fully dark. Detections still flash a red box when dark. |
| Log | Every saved event by session, with thumbnails. Tap to play. |
| Settings | Sensitivity, minimum size, seconds kept before and after, exposure (1/30 to 1/2 s), night boost and ISO, focus lock, zoom reset, battery cutoff. |
| Pinch | Zoom the camera. Wider views cover more sky. |

## Field tips

1. Put the phone on a tripod, plugged into a power bank, pointed at dark sky.
2. Leave Night boost on and focus locked at infinity.
3. With nothing happening, set Sensitivity as high as you can while the **Noise** number in the
   status box stays around 0 to 2. Too high means false triggers; too low means you miss faint meteors.
4. For meteors try 1/8 or 1/4 s exposure. Longer exposure per frame shows fainter streaks.
   Keep 1/30 for lightning.
5. Use Mask on anything that moves or blinks: trees in wind, a neighbor's porch light, the horizon.
6. Keep the app on screen. Leaving the app or pressing the power button stops the camera.

For tuning, each trigger can save a snapshot of exactly what the detector saw to
`Pictures/FlashCatch/Diagnostics`, and the Log screen can share the trigger details as text.

The app also stops on its own when the battery hits your cutoff while unplugged, or if the phone
gets too hot. Clips already captured are kept.

## Free and Pro

- **Free:** photos and video clips carry a small FlashCatch mark in the bottom-right corner, and
  Meteor mode saves JPEG photos only.
- **Pro:** no mark, full RAW (DNG) files in Meteor mode, and streak stacking. Each armed session
  builds `Pictures/FlashCatch/stack_(start time).jpg`, with every catch layered onto one picture
  and updated after each catch. Meteors are blended in only around the streak so stars stay sharp;
  lightning is blended across the whole frame.
- **Test switch:** in test builds, tap the version line at the bottom of Settings 7 times to flip
  between Free and Pro. A Play Store build (`FLASHCATCH_STORE_BUILD=true`) leaves it out. Purchases
  through Google Play come later.

## Building

Every push to `main` builds the APK on GitHub Actions and publishes it to the **latest** release.
On the phone, open the repo's Releases page, download `FlashCatch.apk`, and install it
(Android will ask you to allow installs from your browser the first time).
All builds use the same signing key, so new versions install over old ones. The key lives only in
the repo's GitHub Actions secrets (`SIGNING_KEYSTORE_B64` and `SIGNING_PASSWORD`), never in the code.
