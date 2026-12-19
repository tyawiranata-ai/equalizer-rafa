# Rafa EQ

Native Android equalizer interface and controller for the device output mix.
Minimum Android version: Android 7.0 (API 24).

![Tampilan aplikasi](https://github.com/tyawiranata-ai/equalizer-rafa/blob/main/Gemini_Generated_Image_0aed9dd51078d3ef.jpeg)

## Build

Install JDK 17, Gradle 8.9, and Android SDK Platform 35 / Build Tools 35.0.0,
then run:

```sh
sh build.sh
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`.
GitHub Actions also builds this APK on pushes, pull requests, or manual dispatch
and publishes it as the `rafa-eq-apk` workflow artifact. When a GitHub Release
is published, the workflow uploads `Rafa-EQ.apk` to that release's assets.

## Device support

The app requests Android's output-mix `Equalizer` effect on audio session 0 and
uses the frequency bands and gain range reported by the device. Android and
device firmware do not guarantee that third-party apps can control a global
output effect. On unsupported devices the app displays the reported reason and
does not claim that audio is being processed. Band count, frequencies, and gain
range vary by device. This is a graphic equalizer, not a fully parametric EQ;
the plotted curve and 15-band graph are estimates based on the reported bands.
The graph visualizes 15 standard frequency points, while editable controls
reflect the bands actually exposed by the device. The live output spectrum
visualizer requires the Android audio permission and depends on firmware
support for a global output-mix visualizer.

The 15-band controls are mapped to the device's available global EQ bands; they
cannot change the hardware band count. The subwoofer control adds a low-frequency
boost or cut over 20–200 Hz using the same output EQ, and does not route audio to
a separate subwoofer output. Adjust its rotary knob with a circular or vertical
drag, and double-tap it to reset the gain to 0 dB.

Android does not provide a general public API for reliably inserting a custom
parametric processor into every app's audio output across Android 7 and newer.
