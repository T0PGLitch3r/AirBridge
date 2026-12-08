# AirBridge — AirPlay sender for Android

Cast from an Android phone (Android 10+) to Apple TV, AirPlay speakers, HomePods,
AirPlay-enabled smart TVs and shairport-sync / UxPlay receivers.

| Feature | Works with | How it works |
|---|---|---|
| Screen mirroring | Apple TV, AirPlay TVs | Screen → H.264 → live HLS served from the phone → the TV plays it (2–5 s delay) |
| Cast a video file / link | Apple TV, AirPlay TVs | AirPlay `/play`; the phone serves the file with seek support |
| Play a music file | Apple TV (via `/play`), speakers (via RAOP) | Decoded on the phone, streamed as Apple Lossless |
| Stream phone audio | Speakers, HomePod, Apple TV | Android 10 playback capture → RAOP, live |
| Photos | Apple TV, AirPlay TVs | AirPlay `/photo` with next / previous |

You can also share a video, song or photo straight from the gallery to AirBridge.

## Build
* **GitHub:** push this folder to a repo. The included workflow (`.github/workflows/build.yml`)
  builds the APKs; download them from the run's **Artifacts**.
* **Android Studio:** open the folder and run it (Gradle 8.7+, JDK 17).

## Pairing
Newer Apple TVs and HomePods may refuse an unknown sender. Tap **Pair with this device**; the TV
shows a 4-digit PIN; type it in. The keys are saved, and later connections verify silently
(HomeKit-style SRP-6a + Ed25519 + ChaCha20-Poly1305).
On the Apple TV, *Settings → AirPlay → Allow Access → Anyone on the Same Network* helps.

## Limits
* Mirroring runs as a live stream, so it lags a few seconds. That's fine for video or slides, but not for games.
  Apple's low-latency mirroring protocol uses FairPlay keys that aren't public.
* Apps can block playback capture, such as some DRM video apps; those apps stay silent under "Stream phone audio".
* Speakers that only speak AirPlay 2 with FairPlay (some third-party models) may reject the
  RAOP stream.

## Code map
```
discovery/   mDNS discovery of _airplay._tcp and _raop._tcp
crypto/      TLV8, SRP-6a, HAP pair-setup / pair-verify, encrypted channel
net/         persistent HTTP / RTSP client
airplay/     /play /rate /scrub /stop /playback-info /photo
server/      on-phone HTTP server (file ranges + live HLS)
mirror/      screen encoder + MPEG-TS muxer
raop/        RAOP audio sender, raw ALAC, resampler, file + system audio sources
service/     foreground service + shared cast state
ui/          device list and device controls
```
