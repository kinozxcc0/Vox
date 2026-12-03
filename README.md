# Vox for Android

Vox is a touch-friendly Android port of [ytm-rs](https://github.com/grapedjuice/ytm-rs), a Rust music player created by [grapedjuice](https://github.com/grapedjuice) and the ytm-rs contributors. Vox is an independent community project.

## Get Vox

Download the versioned APK (**Vox-x.x.x.apk**) from [GitHub Releases](https://github.com/kinozxcc0/Vox/releases/latest). Open it on your phone and follow Android’s installation prompts. Release builds are for **ARM64 (arm64-v8a)**. The app declares **Android 8.0 (API 26)** as its minimum Android version.

For in-app updates, open **Settings → About Vox → Updates**. See the [Vox website](https://vox-ytm-rs.vercel.app/) for project information.

## Source and builds

| Directory | Purpose |
| --- | --- |
| [YtmAndroid](YtmAndroid/) | Android Gradle project, Kotlin integration, and app resources |
| [ytm-rs](ytm-rs/) | Rust player, mobile UI, theme presets, and vendored dependencies |

Use the **Vox-source.zip** attached to the matching release to inspect or reproduce that APK’s build. The Android project uses the Gradle wrapper and compile SDK 36. To build the ARM64 native library from the repository, use the Rust Android target, Android NDK, cargo-ndk, and Android ARM64 OpenSSL development libraries. From `ytm-rs/`, build the library into the Android app’s native library directory:

```sh
cargo ndk -t arm64-v8a --platform 26 -o ../YtmAndroid/app/src/main/jniLibs build --release --lib --features "eframe/android-native-activity,rquickjs/bindgen"
```

Then build the Android package from `YtmAndroid/` using the Gradle wrapper.

## Reporting a bug

Include the Vox version, Android version, device model, and steps to reproduce the issue in your [GitHub issue](https://github.com/kinozxcc0/Vox/issues).

## Credits and license

The original Rust player is [ytm-rs](https://github.com/grapedjuice/ytm-rs), by [grapedjuice and contributors](https://github.com/grapedjuice/ytm-rs/graphs/contributors). The Android port is maintained by [kinozxcc0](https://github.com/kinozxcc0). Theme authors are credited in the [preset metadata](ytm-rs/assets/themes/presets/). Dependencies and vendored components retain their own notices.

Vox is distributed under the [GNU General Public License, version 3](LICENSE). See also the [upstream license](ytm-rs/LICENSE). Each release’s source archive corresponds to the APK from that release.
