# ADB pairing dependencies

`app/src/main/cpp/adb_pairing.cpp` adapts the SPAKE2/AES-GCM implementation from
[RikkaApps/Shizuku](https://github.com/RikkaApps/Shizuku), commit
`b844bc491f1790c72328e1a8e5b2349f8978f0ea`,
`manager/src/main/jni/adb_pairing.cpp`. Shizuku contributors license the code
under Apache-2.0; see `Shizuku-LICENSE`. The modified file identifies changes.
No Shizuku name, package identity, icons, or services are shipped.

Pairing framing and TLS exporter usage follow the AOSP Android ADB protocol:
https://android.googlesource.com/platform/packages/modules/adb/+/refs/heads/main/docs/dev/adb_wifi.md
The Java transport only opens loopback sockets. No private Android APIs or
hidden-API exemptions are used.

Unmodified Maven Central archives retained under `deps/adb`:

| Artifact | SHA-256 |
| --- | --- |
| `org.conscrypt:conscrypt-android:2.5.3` | `551ae4e301c571760d1791e647db6ed1dcb10d34dcae7aa12b67f220f2ce98d1` |
| `io.github.vvb2060.ndk:boringssl:20250114` | `366c9af78cee572ffcfad6e8c17650646b9f79492e8177d35226a2a5569f3fbc` |

Sources: https://github.com/google/conscrypt/tree/2.5.3 and
https://github.com/vvb2060/BoringSSL_Android/tree/20250114 . The latter pins
BoringSSL `571a7432a19592c620fa316abde47770dad4f82b`; its exact ISC/OpenSSL/BSD
license notices are included. Conscrypt's Apache-2.0 LICENSE, NOTICE, Netty and
Harmony license files are included as well.

`tools/build-adb-native.ps1` checks archive hashes, extracts Conscrypt classes
and its arm64 library, then builds `libvrhub_pairing.so` against static BoringSSL
crypto with NDK 27.2.12479018 / API 26. Current native builds target Quest arm64.
Our library uses 16 KiB ELF segment alignment; the upstream Conscrypt binary
retains its original alignment. Future 16 KiB-page OS compatibility is not
assumed from successful compilation.

The notices are also shipped inside APK assets under `licenses/adb/`.
