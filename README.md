# AirBridge Alpha

**AirPlay for Android.** Send your phone's screen, videos, music and photos to an Apple TV, AirPlay speakers and HomePods.
It also connects to **LeonidaMenu** for GTA VI on PS5, so your phone can play in the game's radio and appear on the in-game phone.

> ⚠️ **This is an alpha.** A lot already works, but plenty doesn't yet work the way it should (Spotify, for one).
> Expect bugs, and please report them (see [Reporting a bug](#reporting-a-bug)).

---

## Download

**[⬇ AirBridge-Alpha.apk](https://github.com/T0PGLitch3r/AirBridge/raw/apk/AirBridge-Alpha.apk)** (always the latest build)

- Needs **Android 10 or newer**.
- Your phone and the AirPlay device (or PS5) must be on the **same Wi-Fi network**.
- Open the APK on your phone and allow "Install unknown apps" for your browser or file manager if Android asks.

---

## What works (and what doesn't yet)

| Feature | Works with | Status |
|---|---|---|
| Find AirPlay devices on your Wi-Fi | Everything | ✅ Works |
| Stream phone audio (whatever is playing) | AirPlay speakers, HomePod, LeonidaVI | ✅ YouTube and YouTube Music work · ⚠️ **Spotify is unreliable** (see [Known issues](#known-issues)) |
| Play a music file from the phone | Apple TV, speakers, LeonidaVI | ✅ Works |
| Mute the phone while it streams | Phone | ⚠️ Depends on the phone |
| Cast a video file or video link | Apple TV, AirPlay TVs | 🧪 Not tested on real hardware yet |
| Show photos | Apple TV, AirPlay TVs | 🧪 Not tested on real hardware yet |
| Mirror the screen | Apple TV, AirPlay TVs | 🧪 Not tested on real hardware yet · a few seconds of delay |
| Pair with a PIN | Apple TV, HomePod | 🧪 Not tested on real hardware yet |
| **GTA VI:** phone audio on the in-game radio (LeonidaVI) | LeonidaMenu | ✅ Works |
| **GTA VI:** radio pauses / resumes the phone when you change station | LeonidaMenu | 🧪 Being tested |
| **GTA VI:** your phone's screen in the in-game phone | LeonidaMenu | ✅ Works |
| **GTA VI:** control your phone from the in-game phone | LeonidaMenu | ⚠️ Works, still rough |
| **GTA VI:** the web server runs on the phone (no PC needed) | LeonidaMenu | ⚠️ Works, still rough |

---

## Quick start

1. Install the APK and open **AirBridge Alpha**.
2. Wait a few seconds: your Apple TV, speakers (and **LeonidaVI** if the game is running) appear in the list.
3. Tap a device and choose what to send.

The buttons a device can't use are hidden. For example, speakers only show the audio options.

### Apple TV asks for a PIN
Tap **Pair with this device (PIN)**, then type the PIN shown on the TV. AirBridge remembers the pairing.
It also helps to set the Apple TV's **Settings → AirPlay → Allow Access** to **Anyone on the Same Network**.

### Streaming phone audio
**Stream phone audio** sends whatever your phone is playing. Android asks for permission to capture the screen first; that's how
Android lets an app copy other apps' sound, and only the sound is sent.
Use the **Speaker volume** slider for the volume on the speaker.

---

## GTA VI + LeonidaMenu

AirBridge connects to LeonidaMenu (v0.6 or newer) in three ways.

### 1. Your phone on the in-game radio
LeonidaMenu has its own AirPlay speaker called **LeonidaVI**.

1. In the game, open the menu (**R3 + Right**) → **Radio Menu** and switch **AirPlay** on.
2. In AirBridge, tap **LeonidaVI** → **Stream phone audio** (or **Play a music file**).
3. Tune to the AirPlay station on the radio wheel.

**Pause when you change station:** turn on **Radio Menu → AirPlay: auto pause**. When you leave the AirPlay station,
the phone pauses; when you come back, it plays again. *(Being tested; see Known issues.)*

### 2. Your phone's screen in the in-game phone
Your phone appears inside the game's phone, in the **Web Broweser** app.

1. In AirBridge, on the **GTA VI phone (LeonidaMenu)** card, tap **Stream to the in-game phone** and allow screen capture.
2. In the game, open the **Web Broweser** app. On the start page, tap the **📱 Phone screen** tile (or type `phone` in the address bar).

**Picture** changes how your phone fits the game's screen: *Stretch to fill* (default), *Zoom to fill* (crops the edges)
or *Fit* (black bars).

If the game only shows black, turn on **Compatible picture**.

### 3. Control your phone from the game
Tap, swipe, scroll and type on your phone using the game's cursor.

1. On the GTA VI card, tap **Control the phone from the game** → **Open settings**.
2. Find **AirBridge game control** under *Downloaded apps* and turn it on.
3. If Android says it's a **restricted setting**: open AirBridge's **App info**, tap **⋮** (top right) → **Allow restricted settings**,
   then do step 2 again.

In the game:

| You do | Your phone does |
|---|---|
| Tap on the picture | Tap |
| Hold | Long press |
| Drag | Swipe |
| Scroll with the stick | Scroll |
| Browser **Back** | Phone **Back** |
| Browser **Home** | Leave the phone screen |
| Type with the PS5 keyboard | Types into the selected text box (only when the server runs on the phone) |

This uses Android's accessibility feature, the only way an app is allowed to tap on other apps. It only acts on what you do
in the game and doesn't read anything else.

### PC or phone: where the web server runs
The Web Broweser app needs a **Leonida Web Server**. Run it in one of two places:

**On a PC** (the original way): run the `LeonidaWebServer` from LeonidaMenu as usual.
You need the version with AirBridge support, which finds the phone by itself. Allow Node.js through the Windows firewall
for private networks.

**On your phone (no PC needed):**
1. On the GTA VI card, tap **Start the web server**.
2. Tap **Send to PS5**. Enter your PS5's IP address and FTP port (the FTP you use for MP3s).
   This writes `/data/leonida/webrender.cfg` on the PS5. *(Or tap **Save .cfg file** and copy it over yourself.)*
3. Restart the game. The Web Broweser app now connects to your phone.

The game reconnects by itself if AirBridge stops and starts again; you only need to restart the game after the `webrender.cfg` changes.
Give your phone a **fixed IP** in your router, or you'll need to send the file again whenever the phone's IP changes.

---

## Known issues

This is an alpha. These are known:

- **Spotify:** streaming Spotify's audio is unreliable. Some versions block other apps from copying their sound, and then
  AirBridge only gets silence. AirBridge tells you when it hears nothing.
  Phone muting is now off by default to avoid silencing capturable audio. If adverts work but songs remain silent,
  try Spotify Connect or Bluetooth on a compatible receiver; Android playback capture cannot override the source app's capture policy. Spotify on the phone may also keep playing out loud.
- **Muting the phone:** on some phones, silencing the phone's speaker also silences the stream. AirBridge notices and turns
  the sound back on.
- **Apple TV features** (video, photos, mirroring, PIN pairing) haven't been tested on a real Apple TV yet.
- **Mirroring to Apple TV** runs a few seconds behind; it's fine for videos and slides, not for games.
- **In-game phone:**
  - The white address bar and the Close / Back / Reload / Keyboard bar are part of LeonidaMenu, and AirBridge can't hide them.
  - Turning your phone sideways breaks the picture and tap positions; keep it upright.
  - Stretch mode makes text look wide; use *Zoom to fill* if that bothers you.
- **Web server on the phone:** pages may stop updating when the phone's screen turns off.
- **AirPlay 2-only speakers** that need Apple's FairPlay encryption may refuse the stream.
- **Updates:** until the build is signed with a permanent key, each update needs an uninstall, which also resets AirBridge's settings
  (and means sending `webrender.cfg` to the PS5 again).

---

## Reporting a bug

Open an [issue](https://github.com/T0PGLitch3r/AirBridge/issues) and include:

- Your phone model and Android version.
- What you tapped and what happened.
- **If AirBridge crashed:** open it again. It shows *"AirBridge crashed last time"*; tap **Copy** and paste it into the issue.
- **For GTA VI problems:** `/data/leonida/loader.log` and `/data/leonida/airplay_rx.log` from the PS5 (copy them off with FTP).

---

## Privacy and safety

- Everything stays on your **home network**. AirBridge doesn't send anything to the internet.
- **Game control:** taps from the game need a private key, so other devices on your network can't tap your phone.
- **Web server on the phone:** like the PC version, pages opened in the game can't reach other devices on your home network.

---

## Building it yourself

Every push to `main` builds the APK with GitHub Actions and puts it on the
[`apk` branch](https://github.com/T0PGLitch3r/AirBridge/tree/apk).

To build locally: JDK 17 + Gradle 8.7 (or Android Studio), then

```
gradle assembleRelease
```

**Signing:** the workflow signs with a permanent key from two repository secrets, `KEYSTORE_B64` (the keystore, base64)
and `KEYSTORE_PASS`. Without them it falls back to a temporary key, so the APK won't install over an existing AirBridge.

### Code map
```
app/src/main/java/com/t0pglitch3r/airbridge/
  discovery/   finds AirPlay devices (mDNS: _airplay._tcp, _raop._tcp)
  airplay/     Apple TV video, photos, playback (/play, /rate, /scrub, /photo)
  crypto/      Apple pairing (SRP-6a, Ed25519, X25519, ChaCha20-Poly1305) and the encrypted channel
  net/         HTTP / RTSP connection
  raop/        AirPlay audio sender (RTP + ALAC), audio sources, remote control (DACP) and its mDNS responder
  mirror/      screen encoder + MPEG-TS for Apple TV mirroring
  server/      the phone's small web server (files, live stream, in-game page)
  leonida/     GTA VI: in-game phone stream, phone web server (LWR1 protocol), game control, FTP to PS5
  service/     background casting
  ui/          screens
```

---

## Support

AirBridge is free. If you like it, you can [buy me a coffee ☕](https://ko-fi.com/glitch3r).

---

*AirBridge is an independent project and has no connection to Apple, Rockstar Games or Spotify.
AirPlay is a trademark of Apple Inc.*
