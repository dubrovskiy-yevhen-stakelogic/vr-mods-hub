# VR Mods Hub — developer notes

An app for the mod library, version checks and Quest mod updates right on the headset. The Hub supports signed personal mod packs, import of your own signing key, resumable downloads, update history, wireless ADB pairing and per-game performance profiles. It is a normal Android panel in Horizon OS; no separate OpenXR scene is needed.

The default interface language is **English**. **Settings → App language** offers 12 languages. Details: [LOCALIZATION.md](LOCALIZATION.md).

## Running

The build writes the APK to `dist/VR-Mods-Hub-X.Y.Z.apk`, package `org.vrmods.hub` (the version is set only in `version.properties`, see "Release signing and version"). Its SHA-256 is next to it in `.apk.sha256`. After installing, open **VR Mods Hub** from the Unknown sources section of the Quest library.

The Hub detects known games and checks their official GitHub Releases. On opening, a check runs if the last one was more than 15 minutes ago; the check button runs one at once. A background job asks for releases about every 6 hours when a network is available; it never downloads or installs by itself. Android decides the exact time. Repeated notifications about the same release are suppressed; the check can be turned off in Settings.

To install APKs, allow the Hub to install from this source in Android. The final confirmation stays in the Quest system installer. No git is needed on the headset: the app downloads the official APK or a verified change pack and never runs downloaded scripts.

## Supported projects

| Project | Update path in the Hub |
| --- | --- |
| Gran Turismo 2 | Official ZIP → SHA-256 check → APK extraction → package, version and signer check → installer |
| Harry Potter | The same official APK-from-ZIP path; the app imports the player's PC game folder and prepares it on its first start |
| Road Rash: Jailbreak | The same path; the Android build number counts even when the version string has not changed |
| Vice City | Detection/launch; personal signed `.vrmod` packs for a compatible base APK when the original signing key is available |
| San Andreas | The same personal path; the original APK version is never shown as the VR mod version |
| RDR1 | On-headset game build from the player's own Rockstar copy (see [GAME-BUILD-PACK.md](GAME-BUILD-PACK.md)); reads existing RDRVR metadata |
| Syphon Filter 2 | Detection and launch of a test build; no public update channel yet |
| Vigilante 8 | Project card in development, with no invented Quest package or release |

Support for a mechanism in the Hub does not mean a pack exists for every old build. A file received directly from the author can also be opened.

The official APK does not replace the initial import of your own game discs/files. HD/GT4 packs, game data, external models and saves are not updated through this channel. On a signer mismatch the Hub never removes the game or clears its data.

## Personal updates without a PC

1. In the card of an installed game, import **the same JKS/PKCS12 key** its APK was signed with. The Hub checks the certificate and that the private key matches, then stores it encrypted with Android Keystore in a directory excluded from backups.
2. Choose an author-signed `.vrmod` file or a published pack in the release card. The pack must match your base build and engine profile.
3. The Hub verifies the author's RSA signature and the hashes of the current files and the new content, prepares the updated base APK in a private directory and signs it with your key.
4. After preparation, confirm the install in the Android system window.

The update goes over the existing package. Android `MODE_INHERIT_EXISTING` keeps unchanged split APKs and app data; no uninstall/reinstall is used. The current change pack works with files inside the **base APK**. If the changed library is in a separate ARM split, this path is refused for now. Large RDR builds need several gigabytes of free space for preparation, signing and the install session.

The pack author's key and your APK key do different jobs: the first proves where the update comes from, the second lets Android replace the installed build. If the APK came from someone else, you need the key of that exact build. A private key cannot be recovered from an APK or from git. The Hub does not offer to uninstall such an install automatically: saves and part of the game data may not be fully backed up.

RDRVR carries its own `modVersion`/`buildId`; after an update through the Hub, common mod version metadata is written. For an old SA build without metadata the version stays unknown. A GitHub tag is only a hint about the release; compatibility is decided by the signed pack and the hashes of the installed game.

## Publishing by the author

The Hub looks for **`VRMods-<modId>-*.vrmod`** in the latest stable GitHub Release of the official repository from the catalog, for example `VRMods-san-andreas-0.3.2-profile1.vrmod`. A GitHub SHA-256 digest and a size up to 256 MiB are required. A found file is not yet considered compatible: after download, the pinned author signature and the base build are checked.

```powershell
# Once; an existing private key is never overwritten:
node tools/init-mod-authority.mjs
node tools/create-mod-pack.mjs --base inputs/base.apk --updated inputs/updated.apk --mod san-andreas --version 0.3.2 --out releases/VRMods-san-andreas-0.3.2-profile1.vrmod
```

The author's private key stays in `.local/mod-authority.pem` (git-ignored); only `app/src/main/assets/mod-authorities.json` goes into the app. After changing the trusted public keys, rebuild the Hub. The publisher never uploads anything. It includes only changes to known mod files and requires an unchanged manifest/versionCode. A new Vice City APK with a higher versionCode must not be turned into such a pack by swapping the manifest.

Format and commands: [MOD-PACK-PUBLISHING.md](MOD-PACK-PUBLISHING.md).

## CPU/GPU and game profiles

Available: **Balanced — CPU 4 / GPU 3**, **Performance — CPU 5 / GPU 5**, restore, and the RDR profile driven by the game's requests. The game profile is chosen in the card: the Hub applies it at launch and restores the previous values on pause/exit. The RDR mode on Quest 3/3S handles `boost.req`, including the CPU 8 / GPU 7 request. These are system levels, not measured clock speeds or an FPS promise.

Changing levels needs an authorized local ADB shell; APK updates do not depend on ADB.

SPAKE2 pairing with a Wireless debugging code, TLS and local port discovery are built in. If the Meta firmware hides the required page, the first access needs an external ADB client: a compatible Android phone with USB OTG, or a PC. After a restart the access may need to be enabled again.

A restore journal is saved before any setting changes; overheating blocks or pauses the profile. The old RDR helper never runs in parallel: a separate migration action checks the known process and calls its normal stop. Its file is not deleted. Details: [BOOST.md](BOOST.md).

## Build and dependencies

Requires JDK 17+, Android SDK `android-35` and build-tools `35.0.0`. The source tree contains the Java/native dependencies in `app/libs` and `app/src/main/jniLibs`; a normal APK build does not download them and does not need Gradle.

```powershell
.\BUILD.cmd
# Or pass the SDK/JDK:
powershell -NoProfile -ExecutionPolicy Bypass -File tools/build.ps1 -Sdk C:/Android/Sdk -JavaHome C:/Java/jdk-21
```

Rebuilding the native pairing library needs NDK `27.2.12479018`: `tools/build-adb-native.ps1` checks the pinned archive hashes in `deps/adb` and builds the ARM64 library. The publisher, the preview and some host tests need Node.js. The standard Gradle configuration uses AGP 8.7.3 / compileSdk 35 and needs Gradle and its dependencies available separately.

The build compiles, aligns, signs and verifies the APK. The key, version and password are described below.

### Release signing and version

**Version.** `version.properties` (`versionName=X.Y.Z`) is the only version source. `tools/build.ps1`, `app/build.gradle` and `tools/package-source.ps1` read it. versionCode is derived as `X*10000 + Y*100 + Z` (0.3.0 = 300); Y and Z must be 0..99, with no leading zeros and no pre-release labels. Java code reads the version from `org.vrmods.hub.BuildConfig` (`VERSION_NAME`, `VERSION_CODE`). `tools/build.ps1` generates this class, and Gradle generates the same one. To release, change only `versionName`.

**Key.** The long-lived development key `.local/hub-development.keystore` (alias `androiddebugkey`) is also the Hub release key. Its certificate SHA-256 is `117bfbe93153f9ac5504534764dee440a3080b5930bc80f02ad9f6e44928f802`, and installed Hubs only accept self-updates signed with it. Keep an offline backup of the keystore and its password file. If they are lost, installed Hubs cannot be updated in place.

**Password.** The password is never stored in sources and never passed on a command line. apksigner and keytool read it themselves, from the first source found in this order:
1. the environment variable `VRMODS_HUB_KEYSTORE_PASS` (a different name can be given with `-StorePasswordEnv NAME`);
2. the file `-PasswordFile PATH`, or by default `.local/hub-keystore.password`. The file holds only the password, on one line with no trailing newline, and is ignored by git.

The keystore and alias can be overridden with `-KeyStore` / `-KeyAlias` or with `VRMODS_HUB_KEYSTORE` / `VRMODS_HUB_KEY_ALIAS`. Gradle uses the same variables and file.

**Bootstrap on a new PC.** Copy `hub-development.keystore` and `hub-keystore.password` from the backup into `.local/`, then run `.\BUILD.cmd`. If `.local/hub-development.keystore` is missing, the build creates a NEW local key with a random password file and prints a warning. Use such a key only for local testing: installed release Hubs will not update from it.

**Output.** `dist/VR-Mods-Hub-X.Y.Z.apk` (plus `.sha256`) is the self-update asset name. The build compares the signer with the `hub.signerSha256` pin in `app/src/main/assets/catalog.json`. If they differ, the APK is named `VR-Mods-Hub-X.Y.Z-unpinned.apk` and must not be published. Publishing stays manual.

`tools/package-source.ps1` packs `app/src`, `app/libs`, `deps`, `third_party`, the docs, tools and tests, then writes the archive's SHA-256 to a `.zip.sha256` next to it. `.local`, `work`, `dist` and personal keys are excluded. The app contains the `apksig` library classes from SDK 35.0.0, taken from the desktop `apksigner.jar` without the CLI and the duplicate Conscrypt. This is a derived packaging of an SDK component; the Apache-2.0 license and NOTICE are kept in [third_party/apksig/NOTICE.txt](../third_party/apksig/NOTICE.txt) and in the APK assets. ADB/Conscrypt/BoringSSL/Shizuku attribution: [third_party/adb/NOTICE.md](../third_party/adb/NOTICE.md).

## Tests and preview

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File tests/run-core-tests.ps1
powershell -NoProfile -ExecutionPolicy Bypass -File tests/run-build-tests.ps1
powershell -NoProfile -ExecutionPolicy Bypass -File tests/run-signing-key-tests.ps1
node tests/mod-pack.test.mjs
powershell -NoProfile -ExecutionPolicy Bypass -File tests/run-boost-tests.ps1
node tools/merge-locales.mjs
node tools/preview.mjs
```

The preview at `http://127.0.0.1:8765` clearly shows sample data, installs no APK and does not change CPU/GPU. Host tests use temporary keys and a fake ADB. Instrumentation needs an explicitly named device; install tests use a separate package, `org.vrmods.hub.fixture`, never games.

The WebView loads the local interface, never opens external pages with the native bridge and never accepts arbitrary file paths from JavaScript. The list of installed games is never sent to a server. Before an install, the package, signer, hash and allowed version are checked again; personal preparation is bound to the source build.
