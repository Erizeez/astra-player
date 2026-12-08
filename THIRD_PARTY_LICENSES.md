# Third-Party Licenses & Notices

Astra Player builds upon the following third-party libraries and SDKs. Each component remains governed by its own license terms.

## Default Runtime Dependencies

| Component | Coordinate | License | Reference |
| --- | --- | --- | --- |
| AndroidX Core / AppCompat / Annotation / Lifecycle / Security Crypto | `androidx.*` | Apache License 2.0 | <https://developer.android.com/jetpack> |
| AndroidX Media3 (ExoPlayer, DataSource, OkHttp, Common) | `androidx.media3:media3-*:1.6.1` | Apache License 2.0 | <https://github.com/androidx/media> |
| Kotlin / Kotlinx Coroutines | `org.jetbrains.kotlin*`, `org.jetbrains.kotlinx:*` | Apache License 2.0 | <https://github.com/Kotlin/kotlinx.coroutines> |
| SMBJ (`smbj`, `asn-one`) | `com.hierynomus:smbj:0.13.0` | Apache License 2.0 | <https://github.com/hierynomus/smbj> |
| OkHttp & Okio | `com.squareup.okhttp3:okhttp:4.12.0` | Apache License 2.0 | <https://github.com/square/okhttp> |
| Google Tink (transitive via `security-crypto`) | `com.google.crypto.tink:tink-android` | Apache License 2.0 | <https://github.com/tink-crypto/tink> |
| MBassador (transitive via `smbj`) | `net.engio:mbassador` | MIT License | <https://github.com/bennidi/mbassador> |
| SLF4J API (transitive via `smbj`) | `org.slf4j:slf4j-api` | MIT License | <https://www.slf4j.org/license.html> |
| Bouncy Castle (transitive via `smbj`) | `org.bouncycastle:bcprov-jdk18on`, `bcpkix-jdk18on` | Bouncy Castle Licence (MIT-style) | <https://www.bouncycastle.org/licence.html> |
| juniversalchardet | `com.github.albfernandez:juniversalchardet:2.5.0` | MPL 1.1 / GPL 3.0 / LGPL 3.0 (used unmodified under MPL 1.1) | <https://github.com/albfernandez/juniversalchardet> |
| PICO Spatial SDK | `com.pico.spatial:*:6.3.4` | Proprietary — PICO SDK License Terms | <https://developer.picoxr.com/document/distribute/sdk-license-terms/> |

## Test-Only Dependencies (Not Bundled in Release APKs)

| Component | Coordinate | License | Reference |
| --- | --- | --- | --- |
| JUnit 4 | `junit:junit:4.13.2` | Eclipse Public License 1.0 | <https://junit.org/junit4/> |
| AndroidX Test / Espresso | `androidx.test.*` | Apache License 2.0 | <https://github.com/android/android-test> |
| JSON-java | `org.json:json:20240303` | Public Domain | <https://github.com/stleary/JSON-java> |

## Optional / Opt-In Build Extensions (Disabled by Default)

| Component | Coordinate / Mechanism | License | Notes |
| --- | --- | --- | --- |
| Self-built Media3 FFmpeg Decoder AAR | `app/libs/*.aar` | Apache 2.0 (Media3 wrapper) + LGPL 2.1+ (FFmpeg built without `--enable-gpl`) | Not shipped in this repository. Users may build an LGPL-compliant Media3 FFmpeg decoder AAR locally and place it into `app/libs/`. |
| Jellyfin Media3 FFmpeg Decoder | `org.jellyfin.media3:media3-ffmpeg-decoder:1.6.1+1` (`-PenableJellyfinFfmpeg=true`) | **GNU GPL v3.0** | **Disabled by default.** Opting in links a GPLv3 dependency; do not redistribute binaries combining GPLv3 components with proprietary SDKs unless you independently ensure full license and codec-patent compliance. |

## Gradle Wrapper

`gradlew`, `gradlew.bat`, and `gradle/wrapper/gradle-wrapper.jar` are licensed under the Apache License 2.0 by Gradle Inc.
