<p align="center">
  <img src="docs/images/hero.png" alt="Flip Calls: open the flip to answer a WhatsApp, Telegram, Signal or Viber call, close it to hang up" width="100%">
</p>

<h1 align="center">Flip Calls</h1>

<p align="center">
  <b>Your razr answers phone calls when you flip it open.<br>Now it does the same for WhatsApp, Telegram, Signal and Viber.</b>
</p>

<p align="center">
  <a href="../../releases/latest"><img alt="Download the APK" src="https://img.shields.io/badge/Download-APK-1E88E5?style=for-the-badge&logo=android&logoColor=white"></a>
</p>

<p align="center">
  <img alt="Free and open source" src="https://img.shields.io/badge/free-open%20source-blue">
  <img alt="No internet permission" src="https://img.shields.io/badge/internet-none-success">
  <img alt="No root" src="https://img.shields.io/badge/root-not%20needed-success">
  <img alt="Android 12+" src="https://img.shields.io/badge/Android-12%2B-3ddc84">
  <a href="LICENSE"><img alt="License: GPL-3.0" src="https://img.shields.io/badge/license-GPL--3.0-blue"></a>
</p>

---

Your razr is closed and WhatsApp starts ringing. The cover screen shows only a locked, unreadable notification, so
you don't know who it is. You flip the phone open to answer and it just keeps ringing, until you find the green button.
When you're done you snap the phone shut, and the call is still going.

Motorola only handles regular phone calls this way. **Flip Calls brings the same gesture to the apps you actually
call with:**

- 📲 **Flip open → answered.**
- 📕 **Snap shut → hung up.**
- 👀 **Closed phone → you see who's calling**, with their photo and *Answer* / *Decline* right on the cover screen.

No root, no accessibility service, no account. Install it, allow what the app asks for step by step, done.

## What you get

<table>
  <tr>
    <td width="42%"><img src="docs/images/cover-incoming.png" alt="Incoming WhatsApp call on the cover screen"></td>
    <td>
      <h3>See who's calling before you open</h3>
      Name, photo and messenger on the cover screen of the closed phone, instead of a locked, unreadable banner.
      Answer or decline right there, without unlocking. Regular phone calls get the same screen.
    </td>
  </tr>
  <tr>
    <td width="42%"><img src="docs/images/cover-video.png" alt="Incoming Telegram video call on the cover screen"></td>
    <td>
      <h3>The flip does the rest</h3>
      Open the phone and you're talking. Close it and the call ends. Close it while it's still ringing and the
      call is declined. Exactly how your razr already treats phone calls.
    </td>
  </tr>
  <tr>
    <td width="42%"><img src="docs/images/app.png" alt="Flip Calls settings"></td>
    <td>
      <h3>Smart about real life</h3>
      <ul>
        <li><b>On speaker, Bluetooth, a headset or in the car?</b> Closing the phone doesn't hang up. Video calls stay on too.</li>
        <li><b>Answered on the cover screen?</b> The speaker turns on, because the earpiece is inside the flip.</li>
        <li><b>Phone open?</b> Flip Calls stays invisible, and the messenger works exactly as usual.</li>
        <li><b>Half-open, or a wobbly hand?</b> Ignored. Only a real open or close counts.</li>
        <li>Each of the main behaviours has its own switch.</li>
      </ul>
    </td>
  </tr>
</table>

### Works with

| | Flip open → answer · Snap shut → hang up | Caller on the cover screen |
|---|:---:|:---:|
| **WhatsApp** and WhatsApp Business | ✓ | ✓ |
| **Telegram** | ✓ | ✓ |
| **Signal** | ✓ | ✓ |
| **Phone** (regular calls) | Motorola already does this | ✓ |
| Telegram X | should work, untested | should work, untested |
| Viber | should work, untested (its calls use Android's standard call notification) | should work, untested |

Multiple accounts are supported. Calls are recognised mainly by their structure rather than their text, so the
messenger's language is not a problem. The app itself speaks **English, Čeština, Deutsch, Español, Français, Italiano, Polski,
Русский and Українська**.

Made for and tested on the **Motorola razr 60 ultra** (Android 16 and 17). Other razr models with a cover screen
should work as well, but they haven't been tested yet. Have one?
[Tell us how it goes](https://www.reddit.com/r/razr/comments/1yn57ji/i_made_a_free_app_so_the_razr_answers_whatsapp/).

## Up and running in 2 minutes

1. **[Download the APK](../../releases/latest)** and install it.
   <sub>Want updates to arrive by themselves? Add `https://github.com/coredo-eu/flip-calls` to
   [Obtainium](https://github.com/ImranR98/Obtainium): it installs Flip Calls from this page and tells you about new releases.</sub>
2. Open Flip Calls and tap **Notification access** → allow it.
   <sub>This is how Flip Calls sees a call ringing and presses its buttons.</sub><br>
   <sub>**Android says “Restricted setting”?** That's its standard block for apps installed outside an app store. Close the
   message, open **Settings → Apps → Flip Calls → ⋮ → Allow restricted settings**, then try again.
   ([Google's explanation](https://support.google.com/android/answer/12623953))</sub>
3. The app then asks for four more things, one after the other: **notifications**, **display over other apps**,
   **usage access** and **answering calls**.
   <sub>Android only lets the caller screen open on the closed phone with the second one. The third tells Flip Calls when
   a messenger's own call screen is up: on a locked phone it presses Answer for Telegram only then, or Android 17
   refuses Telegram the microphone and the call is lost. The fourth lets Answer on the card pick up a regular phone
   call on the closed phone, where the dialer's own call screen cannot come up; messenger calls don't need it.</sub>
4. Let it use the cover screen: **Settings → External display → App settings → Flip Calls → Allow on external display**.
   <sub>The wording varies a little by model and language.</sub>

That's it. Tap **Show an example call** to see the cover screen right away.

Questions, bugs, ideas? Join the [discussion on r/razr](https://www.reddit.com/r/razr/comments/1yn57ji/i_made_a_free_app_so_the_razr_answers_whatsapp/) or [open an issue](../../issues).

<details>
<summary><b>Optional: a perfectly clean cover screen</b></summary>

<br>

While a messenger rings, Android still lays the messenger's locked notification banner over the top of the cover
screen. Flip Calls can hide that banner for incoming calls, but Android only lets it do so after a one-time link
that has to be created from a computer with [adb](https://developer.android.com/tools/adb):

```sh
adb shell cmd companiondevice associate 0 eu.coredo.flipcalls 02:00:00:00:F1:1C
```

From then on, the messengers' incoming-call notifications stay off the lock screen while the phone is closed, and
come back the moment you open it. Message notifications are never touched.

</details>

## FAQ

<details>
<summary><b>Does it drain the battery?</b></summary>
<br>
No. The hinge sensor only reports when the flip actually moves, and Flip Calls does nothing in between. It only
checks things while a call is ringing or going on.
</details>

<details>
<summary><b>Can it read my messages?</b></summary>
<br>
It looks at notifications from WhatsApp, Telegram, Signal, Viber and the Phone app only, and ignores everything else on
arrival. It has <b>no internet permission</b>, so nothing can leave your phone. Its small on-device log records
the app, the flip angle and which button was pressed, never names or message text.
</details>

<details>
<summary><b>How does it answer a call without root?</b></summary>
<br>
Every messenger shows an incoming call as a notification with <i>Answer</i> and <i>Decline</i> buttons. Flip
Calls presses those buttons for you, exactly as if you'd tapped them in the notification shade, and then checks
that the call was really picked up.
</details>

<details>
<summary><b>Will it work on my phone?</b></summary>
<br>
It's built and tested on the razr 60 ultra with Android 16 and 17. Other Motorola razr models with a cover screen
should work, but haven't been tested yet. Other flip
phones with a hinge sensor will probably get answer-on-open and hang-up-on-close, but the cover-screen caller view
relies on Motorola's cover-screen settings. Open an issue and tell us how it goes.
</details>

<details>
<summary><b>Why isn't it on Google Play or F-Droid?</b></summary>
<br>
Not yet. F-Droid only takes apps that have been public for six months, so mid-2027 at the earliest. For now, install the APK
from <a href="../../releases/latest">Releases</a>; updates install over the previous version. For automatic updates, add
this page to <a href="https://github.com/ImranR98/Obtainium">Obtainium</a>.
</details>

## Privacy

- **No internet permission.** Nothing leaves the phone, ever.
- Notification access is used only for the supported apps.
- Contacts access is optional and used only to find a caller's photo when the messenger doesn't provide one.
- Usage access is used only to see whether the calling app's own screen is up, right before Answer is pressed.
- Answering calls is used only to pick up a regular call when you tap Answer on the card.
- No ads, no analytics, no account.

<details>
<summary><h2>For developers</h2></summary>

### How it works

```
 messenger notification ─┐
                         ├─▶ CallModel      what is ringing, which button is Answer / Decline / Hang up
 hinge-angle sensor ─────┤
                         ├─▶ FlipPolicy     opened while ringing → answer · closed in a call → hang up
 audio route ────────────┘
                              │
                              ├─▶ presses the messenger's own notification button
                              └─▶ CardActivity   caller screen on the cover display (closed flip only)
```

- **`CallListener`** is a notification-listener service. It watches only the supported apps and keeps the hinge
  sensor registered.
- **`CallModel`** recognises calls from the notification's shape (`CallStyle`, full-screen intent, actions), not
  from its text. It is pure Kotlin and unit-tested.
- **`FlipPolicy`** decides what an open or close means: answer only if the flip was closed while ringing, hang up
  only if it was open during the call, with hysteresis between 15° and 150°. It is unit-tested.
- **`CardActivity`** is the caller screen, laid out for the 1080 × 1272 cover display and shown over the lock
  screen. Its buttons work without unlocking.
- **`LockscreenCalls`** keeps incoming-call channels off the lock screen while the flip is closed.

### Build

```sh
./gradlew testDebugUnitTest assembleRelease
```

JDK 17+ and the Android SDK (API 36) are needed. The release build is signed only if a key is provided:
`FLIP_KEYSTORE` (path to a PKCS#12 file with alias `flip-calls`) and `FLIP_KEYSTORE_PASSWORD`. The GitHub Actions
workflow builds the APK on every push to `main` from the repository secrets `FLIP_KEYSTORE_B64` and
`FLIP_KEYSTORE_PASSWORD`.

### On-device test bench

`tools/flipcheck.sh` drives the real code path end to end on a phone. A small companion app, `testcaller`
("Test messenger"), posts real call notifications in the style of each messenger. The flip is simulated through
a test hook that only adb can reach. The bench then checks the log for the right button being pressed.

```sh
./gradlew :testcaller:assembleDebug && adb install -r testcaller/build/outputs/apk/debug/testcaller-debug.apk
tools/flipcheck.sh <adb-serial>                 # phone closed: 27 scenarios on the cover screen
tools/flipcheck.sh <adb-serial>                 # phone open: 14 scenarios, nothing of ours may appear
SHOTS=/tmp/shots tools/flipcheck.sh <serial>    # also saves screenshots
```

</details>

## License

Free and open source under [GPL-3.0](LICENSE).

<sub>Not affiliated with Motorola, WhatsApp, Telegram, Signal or Viber; their names are used only to say which apps Flip
Calls works with. Names in the screenshots are made up; portraits from <a href="https://www.pexels.com/license/">Pexels</a>.</sub>
