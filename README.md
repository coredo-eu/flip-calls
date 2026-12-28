<p align="center">
  <img src="docs/images/hero.png" alt="Flip Calls: open the flip to answer a WhatsApp, Telegram, Signal or Viber call, close it to hang up" width="100%">
</p>

The Motorola razr answers regular phone calls when you open the flip. Flip Calls does the same for WhatsApp, Telegram,
Signal and Viber calls:

- **Open the flip** and the call is answered.
- **Close the flip** and the call ends. If it is still ringing, it is declined.
- **While the phone is closed**, the cover screen shows who is calling. Swipe up on Answer or Decline. Once you
  answer, the messenger's own call screen comes up on the cover.

Free and open source. No internet access, no root, no account. Android 12 or newer.

**[Download the latest APK](../../releases/latest)**

<p align="center">
  <img src="docs/images/cover-incoming.png" width="32%" alt="Incoming WhatsApp call on the cover screen">
  <img src="docs/images/cover-video.png" width="32%" alt="Incoming Telegram video call on the cover screen">
  <img src="docs/images/cover-signal.png" width="32%" alt="Incoming Signal call on the cover screen">
</p>

## Supported apps

| App | Open to answer, close to hang up | Caller on the cover screen |
|---|---|---|
| WhatsApp and WhatsApp Business | yes | yes |
| Telegram | yes | yes |
| Signal | yes | yes |
| Viber | not tested yet | not tested yet |
| Telegram X | not tested yet | not tested yet |
| Phone (regular calls) | the razr does it already | yes, and Answer opens the Phone app's call screen on the cover |

Several accounts in one messenger work. Calls are recognised mainly by the structure of the notification, not by its
text, so the messenger's language doesn't matter.

## How it behaves

- Closing the phone doesn't end the call when you're on speaker, Bluetooth, a headset, USB audio or Android Auto,
  or in a video call.
- If you answer on the cover screen, the call goes to the speaker, because the earpiece is inside the flip. With
  headphones, Bluetooth or a car connected, it goes there instead.
- WhatsApp and Telegram don't tell Android about their calls, so a car or Bluetooth headphones never ring for them.
  While one is connected, Flip Calls shows their ringing calls there too, with Answer and Decline. Not yet tested in
  a real car.
- In a car with Android Auto, with the phone closed, a regular call opens the Phone app's own call screen on the cover
  instead of the caller card. Answer on the car's screen opens that screen, and on the closed phone Android won't open
  it on the inner screen, so without it Answer in the car does nothing. Tested with Android Auto's car emulator.
- Do Not Disturb is respected: a call it silences gets no card.
- While the phone is open, Flip Calls shows nothing, and the messengers work as usual.
- A half-open flip is ignored. Only a full open or close counts.
- Answering, hanging up, the caller card, the speaker and calls in the car each have their own switch in the app.

## Install

1. Download the APK from [Releases](../../releases/latest) and install it.
2. Open Flip Calls, tap **Notification access** and allow it.
3. Allow the other permissions the app asks for, one after another. What each one is for is in
   [Permissions and privacy](#permissions-and-privacy).
4. Allow Flip Calls on the cover screen: Settings → External display → App settings → Flip Calls → Allow on
   external display. The wording differs a little between models and languages.
5. Tap **Show an example call** to check that the caller card appears.

If Android says "Restricted setting" in step 2, that is its standard block for apps installed outside an app store.
Close the message, open Settings → Apps → Flip Calls → ⋮ → Allow restricted settings, and try again
([Google's explanation](https://support.google.com/android/answer/12623953)).

New versions install over the old one. To get them automatically, add `https://github.com/coredo-eu/flip-calls` to
[Obtainium](https://github.com/ImranR98/Obtainium).

## Permissions and privacy

Flip Calls has no internet permission, so nothing can leave the phone. No ads, no analytics, no account.

| Permission | What it is used for |
|---|---|
| Notification access | To see a call ringing and press the Answer, Decline or Hang up button in the messenger's notification. Notifications from other apps are ignored. |
| Notifications | Without it, the caller card may not appear on the closed phone. |
| Display over other apps | Lets the caller card open on the closed phone. |
| Usage access | On a locked phone, Telegram can take a call only once its own call screen is up. Flip Calls checks for that screen before it presses Answer; otherwise Android 17 doesn't give Telegram the microphone and the call is lost. |
| Answer calls | Lets the Answer button on the card pick up a regular phone call. Messenger calls don't need it. |
| Contacts (optional) | The caller's photo from your contacts: the contact the call points to, or one with the same name and an account of that messenger when the messenger sends no photo. |
| Manage own calls (no prompt) | Lets a ringing WhatsApp or Telegram call show in the car or Bluetooth headphones, through Android's call service. |
| Change audio settings (no prompt) | Puts a call answered on the cover screen on the speaker. |
| Keep the screen on (no prompt) | On the closed, unlocked phone, while a call rings in the app's own pop-up instead of the caller card, keeps the cover screen on until the call stops ringing. |

The app keeps a short log on the phone: which app called, the flip angle and which button was pressed. It never
records names or message text.

## Phones and languages

Made for and tested on the Motorola razr 60 ultra with Android 16 and 17. Other razr models with a cover screen
should work, but haven't been tested yet. Other flip phones with a hinge sensor will probably get open to answer and
close to hang up, but not the caller card, which depends on Motorola's cover-screen settings.

The app is in English, Czech, German, Spanish, French, Italian, Polish, Russian and Ukrainian.

Tried it on another phone, found a bug or have an idea? Write in the
[discussion on r/razr](https://www.reddit.com/r/razr/comments/1yn57ji/i_made_a_free_app_so_the_razr_answers_whatsapp/)
or [open an issue](../../issues).

## FAQ

<details>
<summary>How does it answer a call without root?</summary>

Every messenger shows an incoming call as a notification with Answer and Decline buttons. Flip Calls presses those
buttons for you, exactly as if you had tapped them, and then checks that the call was really picked up.

</details>

<details>
<summary>Does it drain the battery?</summary>

No. The hinge sensor reports only when the flip moves, and Flip Calls does nothing in between. It does real work only
while a call is ringing or in progress.

</details>

<details>
<summary>The messenger's own banner still covers the top of the cover screen. Can it go?</summary>

Yes, but Android allows that only after a one-time link made from a computer with
[adb](https://developer.android.com/tools/adb):

```sh
adb shell cmd companiondevice associate 0 eu.coredo.flipcalls 02:00:00:00:F1:1C
```

After that, the messengers' incoming-call notifications stay off the lock screen while the phone is closed and come
back as soon as you open it. Message notifications are never touched.

</details>

<details>
<summary>Why isn't it on Google Play or F-Droid?</summary>

Not yet. F-Droid accepts apps only after six months in public, so mid-2027 at the earliest. Until then, use the APK
from [Releases](../../releases/latest) or Obtainium.

</details>

## For developers

<details>
<summary>How it works, how to build, the test bench</summary>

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

- `CallListener` is a notification-listener service. It watches only the supported apps and keeps the hinge sensor
  registered.
- `CallModel` recognises calls from the notification's shape (`CallStyle`, full-screen intent, actions), not from its
  text. It is pure Kotlin and unit-tested.
- `FlipPolicy` decides what an open or close means: answer only if the flip was closed while ringing, hang up only if
  it was open during the call, with hysteresis between 15° and 150°. It is unit-tested.
- `CardActivity` is the caller screen, laid out for the 1080 × 1272 cover display and shown over the lock screen. Its
  buttons work without unlocking. After Answer, the messenger's own call screen is put on the cover.
- `CallAudio` keeps a call answered on the closed phone audible: the speaker, or the headphones, Bluetooth or car
  connected.
- `Bridge` shows a ringing WhatsApp or Telegram call to a car or Bluetooth headphones as a self-managed call.
- `LockscreenCalls` keeps incoming-call channels off the lock screen while the flip is closed.

### Build

```sh
./gradlew testDebugUnitTest assembleRelease
```

You need JDK 17+ and the Android SDK (API 36). The release build is signed only if a key is provided: `FLIP_KEYSTORE`
(path to a PKCS#12 file with alias `flip-calls`) and `FLIP_KEYSTORE_PASSWORD`. The GitHub Actions workflow builds the
APK on every push to `main` from the repository secrets `FLIP_KEYSTORE_B64` and `FLIP_KEYSTORE_PASSWORD`.

### On-device test bench

`tools/flipcheck.sh` runs the real code path end to end on a phone. A small companion app, `testcaller` ("Test
messenger"), posts real call notifications in the style of each messenger, and has a test call line that rings
through the real Phone app (from fictional +1 555-555-01xx numbers, and from 112 for the emergency rule; nothing is
dialled). The flip is simulated through a test hook that only adb can reach. The bench then checks the log for the
right button being pressed, and that there is never more than one call screen.

```sh
./gradlew :testcaller:assembleDebug && adb install -r testcaller/build/outputs/apk/debug/testcaller-debug.apk
tools/flipcheck.sh <adb-serial>                 # phone closed: 65 scenarios on the cover screen (6 need it unlocked)
tools/flipcheck.sh <adb-serial>                 # phone open: 17 scenarios, nothing of ours may appear
SHOTS=/tmp/shots tools/flipcheck.sh <serial>    # also saves screenshots
tools/flipcheck-selftest.sh                     # checks the bench itself: no command used that is not defined
tools/flipcheck-car.sh <adb-serial>             # in the car: Android Auto's car emulator presses Answer on its screen
                                                # and the steering wheel's call key (setup at the top of the script)
```

Test calls never vibrate. If adb is lost in the middle of a run, the test line and Flip Calls' test mode end by
themselves 15 minutes after the bench's last command.

</details>

## License

Free and open source under [GPL-3.0](LICENSE).

Not affiliated with Motorola, WhatsApp, Telegram, Signal or Viber; their names are used only to say which apps
Flip Calls works with. Names in the screenshots are made up; portraits from [Pexels](https://www.pexels.com/license/).
