# VoiceCam

A camera app for the Samsung Galaxy S24 FE that you control by voice. Say **"Rhett"** followed
by what you want, or just say **"Click"** to take a picture. Simple commands work offline and instantly; anything else goes to Claude,
which picks the settings for the look you describe.

## Install on the phone

1. On the phone, open the latest release: https://github.com/Dreadriel/Voip_Cam/releases/latest
2. Tap **VoiceCam.apk**. If Android asks, allow your browser to install unknown apps.
3. Open VoiceCam, allow Camera and Microphone.
4. Tap the gear, paste a Claude API key (from https://console.anthropic.com), and save.

Builds signed with a throwaway key can't install over each other: uninstall the old VoiceCam
first. To fix that, add the repository secrets `SIGNING_KEYSTORE_B64`, `SIGNING_STORE_PASSWORD`,
`SIGNING_KEY_ALIAS` and `SIGNING_KEY_PASSWORD`, and every later build will update in place.

## Talking to it

The app listens while it is open. Start with a trigger word ("Rhett" or "Click"), then keep
talking for 10 seconds without repeating it. "Click" on its own takes a photo.

| Say | What happens |
|---|---|
| "Rhett, take a picture" / "Rhett, take 5 photos" | Shoots (with the timer, if one is set) |
| "Rhett, ISO 400" / "shutter 1/250" / "shutter 2 seconds" | Manual exposure |
| "Rhett, brighter" / "exposure minus 1" | Exposure compensation |
| "Rhett, zoom 3x" / "zoom in" / "ultra wide" | Zoom |
| "Rhett, white balance cloudy" / "lock white balance" | Colour |
| "Rhett, macro" / "focus at 2 meters" / "focus at infinity" | Focus |
| "Rhett, night mode" / "portrait mode" / "HDR" | Samsung processing modes, if the phone offers them to apps |
| "Rhett, flash auto" / "torch on" / "timer 10" / "16 by 9" / "black and white" | The rest |
| "Rhett, reset" | Everything back to automatic |
| "Rhett, open the gallery" / "show my photos" | Opens Gallery on your newest shot; swipe to see the rest |
| "Rhett, my dog won't sit still" / "make it moody" / "it looks too yellow" | Claude chooses settings and tells you what it did |

Photos are saved in DCIM/Camera next to Samsung Camera's, and the thumbnail opens them in
Samsung Gallery the same way the built-in camera does.

Other controls: tap the mic (or press volume down) to talk without the wake word, volume up
takes a photo, tap the preview to focus, pinch to zoom, and the chip at the top turns passive
listening on or off.

## How it works

- `CameraEngine.kt`: CameraX plus Camera2 interop for manual sensor control and Samsung's
  camera extension modes.
- `VoiceListener.kt`: Android speech recognition in a continuous loop (paused while the app speaks).
- `CommandParser.kt`: offline parsing of plain commands.
- `ClaudeBrain.kt`: sends the request, the current settings and the phone's capabilities to
  Claude with one `set_camera` tool.
- `.github/workflows/build-apk.yml`: builds the APK on every push and publishes it as a release.
