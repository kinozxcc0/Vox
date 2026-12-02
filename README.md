# Vox for Android

Vox is an Android adaptation of [ytm-rs](https://github.com/grapedjuice/ytm-rs), a music player built in Rust by [grapedjuice](https://github.com/grapedjuice) and the ytm-rs contributors. This repository contains the Android project and the modified Rust source used by the port. Vox is a community project and is unaffiliated with Google and YouTube.

## Download and install

Get the signed **Vox.apk** from [GitHub Releases](https://github.com/kinozxcc0/Vox/releases) or the [Vox website](https://vox-ytm-rs.vercel.app/). Each binary release should include an accompanying **Vox-source.zip** that corresponds to that APK.

1. Download `Vox.apk` to your Android device.
2. Open the APK and follow the Android installation prompt.
3. If Android asks for permission to install from your browser or file manager, allow it for the app you used to open the APK.
4. To update an existing installation in place, use an APK signed with the same key and a compatible version code.

The Android project currently declares Android 8.0 (API 26) as its minimum SDK. Device-specific issues can be reported through the [Vox website](https://vox-ytm-rs.vercel.app/) with the Vox version, Android version, device model, and reproduction steps.

## What changed for Android

The Vox port adds Android packaging and branding and adapts the upstream interface to touch controls, portrait layouts, and Android system insets. It includes Android-specific work for playback and app lifecycle, media controls, account sign-in integration, and mobile settings. This notice describes the Android adaptation as documented on **2026-12-02**. See the repository history and release notes for individual changes.

## Repository layout

| Path | Contents |
| --- | --- |
| [`YtmAndroid/`](YtmAndroid/) | Android Gradle project, app manifest, Kotlin code, resources, and Android setup helpers |
| [`ytm-rs/`](ytm-rs/) | Upstream-derived Rust code and its assets, documentation, and vendored dependencies |
| [`Release-Vox.cmd`](Release-Vox.cmd) | Windows release wrapper for the native build, Gradle packaging, APK signing, and optional ADB install |
| [`LICENSE`](LICENSE) | Full GNU General Public License, version 3 |

## Build and release notes

The checked-in Android project uses the Gradle wrapper. The release wrapper expects a JDK, Android SDK Build-Tools, an Android NDK/Rust toolchain for the native library, and local release signing configuration. The checked-in Android Gradle configuration specifies compile SDK 36. The native library must be built and placed where Gradle can package it for the supported Android ABI.

The current repository snapshot contains the release wrapper, but the wrapper references helper files that need to be supplied from the release build tree:

- `Build-Vox-Account.cmd` for the native build
- `Vox-BumpVersion.ps1` for updating the release version
- `Vox-AutoSign.ps1` when using the `--auto-sign` option

Use the matching helper versions from the exact APK build and retain the build instructions and required source inputs with the release. Keep signing keys, passwords, local SDK paths, and service credentials in local configuration. A release signing key is required to produce an APK that can update an installation signed with that key.

## Credits and attribution

- **ytm-rs** by [grapedjuice](https://github.com/grapedjuice) and [upstream contributors](https://github.com/grapedjuice/ytm-rs/graphs/contributors) for the original Rust project and player.
- **Vox Android adaptation** maintained by [kinozxcc0](https://github.com/kinozxcc0).
- **Community theme presets** credited in the upstream [preset metadata](ytm-rs/assets/themes/presets/), including Dynamic Background by **chengggit**, Apple Music by **tposejank**, Spinning Record by **Xtremerspro**, and Glassy Blur by **ankit008-mishra**.
- **Dependencies and vendored components** retain their own notices and applicable terms. See the Rust [manifest](ytm-rs/Cargo.toml), [vendored source](ytm-rs/vendor/), and the Android [Gradle configuration](YtmAndroid/).
- Third-party service names, marks, and media remain associated with their respective owners. The software license applies to covered code and does not grant rights to third-party music or artwork.

## License and corresponding source

The upstream Rust manifest identifies ytm-rs as **GPL-3.0-only**. Vox distributes the covered derivative under the **GNU General Public License, version 3**. See the complete [root LICENSE](LICENSE) and the preserved [upstream LICENSE](ytm-rs/LICENSE). Preserve applicable copyright, license, attribution, and modification notices when redistributing the project.

For each published APK, offer the corresponding source for that exact build from the release, with the relevant notices and scripts used to control compilation and installation. Include the modified Rust and Android sources and any required build helpers that belong in the corresponding source. Verify that the published archive contains those files. A ZIP generated from the current branch alone may differ from an older APK build.
