# MeteorCatch

An Android camera app that watches the sky and saves only the moments that matter: a meteor
streak or a lightning flash. Everything else is thrown away.

## How it works

- The camera records H.264 video continuously, but only the last few seconds stay in memory.
- Every frame is shrunk to a coarse brightness grid and compared to a slowly adapting background.
- **Meteor mode** fires on a small bright streak, or on a blob that moves fast in a steady
  direction. Slow movers such as planes and satellites, and whole-sky changes, are ignored.
- **Lightning mode** fires when a large share of the sky brightens at once.
- On a trigger it saves a clip from a few seconds before to a few seconds after to
  `Movies/MeteorCatch`, plus the brightest frame as a photo in `Pictures/MeteorCatch`.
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
| Settings | Sensitivity, minimum size, seconds kept before and after, frame rate, night boost and ISO, focus lock, battery cutoff. |

## Field tips

1. Put the phone on a tripod, plugged into a power bank, pointed at dark sky.
2. Leave Night boost on and focus locked at infinity.
3. With nothing happening, set Sensitivity as high as you can while the **Noise** number in the
   status box stays around 0 to 2. Too high means false triggers; too low means you miss faint meteors.
4. Try 15 fps for meteors. Longer exposure per frame shows fainter streaks.
5. Use Mask on anything that moves or blinks: trees in wind, a neighbor's porch light, the horizon.
6. Keep the app on screen. Leaving the app or pressing the power button stops the camera.

The app also stops on its own when the battery hits your cutoff while unplugged, or if the phone
gets too hot. Clips already captured are kept.

## Building

Every push to `main` builds the APK on GitHub Actions and publishes it to the **latest** release.
On the phone, open the repo's Releases page, download `MeteorCatch.apk`, and install it
(Android will ask you to allow installs from your browser the first time).
All builds use the same signing key, so new versions install over old ones. The key lives only in
the repo's GitHub Actions secrets (`SIGNING_KEYSTORE_B64` and `SIGNING_PASSWORD`), never in the code.
