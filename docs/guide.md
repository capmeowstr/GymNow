# GymTime guide

[Back to GymTime](../README.md)

## Install the APK

[Download the signed v0.3.2 APK](https://github.com/capmeowstr/GymNow/releases/download/v0.3.2/Gym_Now_v0_3_2.apk). It runs on Android 8.0 or later with a current Android System WebView.

This APK supports fresh installs and updates from the v0.3.0 release. The
v0.3.1 APK used a different signing key, so Android will block an in-place
update from that version.

## Install the v1.2.1 beta

[Get the APK and checksum](https://github.com/capmeowstr/GymNow/releases/tag/v1.2.1). The beta uses a different signing key from v0.3.2. If you have v0.3.2 installed, uninstall it first and set up your gym and sign-in again after installing the beta. Uninstalling clears GymTime's local data.

## First launch in v0.3.2

[Open the illustrated quick start](./gym-now-quick-start.png).

1. Open GymTime and tap **Use website** at the initial sign-in prompt.
2. Tap **Gym** and choose your branch before completing sign-in. On a fresh
   v0.3.2 install, Keat Hong is selected by default and booking can resume as
   soon as you sign in.
3. Sign in with your Ark account on the page below the GymTime buttons.
4. Tap **Book now** if booking hasn’t started. GymTime reuses an existing
   booking or books the current slot under an eligible subscription. When
   Ark’s entry page opens, tap **Unlock** once you reach the door.

## Account and entry

To opt in or change your saved login later, choose
**Account → Save Ark login / change password**.

- **Account → Forget saved password:** deletes the saved credential and its
  encryption key; the current website session remains signed in until expiry.
- **Account → Switch Ark account / sign out:** deletes saved credentials,
  app cookies, site storage and the remembered subscription. The next account
  can use Save Ark login or sign in on the website.
- **Gym:** choose another branch before making a booking there.
- **Chrome:** optional external Remote Entry. Chrome uses a separate sign-in;
  saved passwords and automatic Main Door selection apply inside GymTime.

## Entry only

Entry only is available in the v1.2.1 source build.

1. Choose your gym. Open **Account → Add Entry only to home screen** and
   confirm in your Android launcher.
2. At the gym, tap **Entry only** on your home screen. The shortcut checks
   your current booking at the selected gym. Sign in if Ark asks.
3. When Remote Entry opens, tap **Unlock** at the door. If the gym has no
   current booking, tap **Book now** when you want to reserve the current slot.

**Account → Check entry only** runs the same check inside GymTime, including
on launchers that don’t support pinning.

## Booking end time

In the v1.2.1 source build, the header shows **Booked until** once GymTime
verifies your current booking. The time is in Singapore time. If the slot
ends after midnight, the line includes the date. GymTime clears the line
when the slot ends or when you change gyms.

## Setup and booking in v1.2.1

The signed download above is v0.3.2.

1. On a fresh install, search for your branch in **Choose gym**. GymTime remembers your choice.
2. Tap **Sign in to Ark** if needed. To opt into automatic sign-in, use **Account → Save Ark login**.
3. Tap **Book now** when you want to reserve a slot. Opening GymTime or changing gyms
   waits for this tap. The app checks for a current booking first.
4. If a reservation is unavailable or you need to check the result, tap **Open Ark website**.
   Your browser may ask you to sign in separately.

Changing gyms clears the prior entry link and subscription choice. If only one active
subscription covers the selected gym, GymTime uses it automatically.

## Saved-password behavior

The optional saved-login form saves only after successful authentication. Requests
follow Ark's ordinary browser login protocol: obtain a fresh login flow and
CSRF token, submit the password to the exact official HTTPS login endpoint,
then confirm `/sessions/whoami`. Both the current `identifier` field returned
by Ark's flow and the older `password_identifier` field are supported.

An explicit booking or entry check gets at most one automatic sign-in attempt. Wrong passwords,
rate limiting, unfamiliar flows and additional verification stop automation.
Update the password through Account, or complete the official website login
and tap Book now. An explicit Book now or Entry only action starts a new attempt.
If the saved credential cannot be decrypted, enter it again through Account.

The saved account is checked against the returned Ark identity. Booking also
checks that an existing session belongs to the saved account before doing any
booking work. Switching accounts removes the previous credential and pass.

## Credential storage and privacy

The email, password and verified Ark account ID are encrypted together with
AES-256-GCM, using a fresh random IV per save and authenticated app-specific
context. The encryption key is generated in Android Keystore and is
non-exportable through the app APIs. Hardware protection depends on the phone.
Only ciphertext is written to the app's private preferences. There is no
plaintext credential fallback. Removing a saved login deletes both its record
and key. Android app backup is disabled; a key unavailable after reinstall or
transfer requires entering the credential again.

The key does not require a biometric prompt on each use, enabling automatic
login while the user has the app open. Protect access to the phone with its
screen lock. Password fields are masked, not saved in UI instance state, and
the app and login dialog prevent ordinary Android screenshots/recents previews.
Java/JavaScript plaintext references are released after the login operation;
managed runtimes do not guarantee immediate erasure of immutable strings.

Credentials are sent only in HTTPS request bodies directly to
**api.arkkies.com**. They are not sent to a helper backend, included in URLs,
written to web storage, logged, or exported in the source archive. WebView
remote debugging is disabled. There is no analytics or server account store.
The only declared permission is Internet access. No accessibility/macro setup,
contacts, location, notification or additional NFC permission is needed for
an existing NFC task that launches this app. A normal launch waits for Book now.

## Booking and entry behavior

The existing subscription/booking engine and Main Door helper are retained.
They check the current session, retrieve existing bookings first, select a
covered active gym subscription and the slot containing now, recheck for an
existing booking, submit at most one booking request, and verify the result.
Pending markers are scoped to the authenticated account and slot. An uncertain
booking result is not automatically reposted, including after sign-in renewal.
No membership purchases are made. Door unlocking stays on Ark's page.

## Build from source

The builder supports x86-64 Windows and Linux and requires JDK 17 or later, Python 3 and Node.js.

Run `python build.py` on Windows or `python3 build.py` on Linux. The builder
downloads the pinned SDK from Google, verifies its checksums, runs the unit
tests and writes the locally signed APK to `build/`. Set `GYM_NOW_TOOLCHAIN` to
reuse an existing tool directory. Add `--unsigned` to produce an aligned APK for
release signing.

The shared source archive contains no private signing key. Building it without
the original private `.signing` directory generates a new local signing key,
which Android treats as a different signer when installing an update. Use the
original app signing key to install over an existing GymTime release.

Optional browser tests: install Playwright and Chromium, then run
`node --test tests/entry-selector.test.js`. All browser fixtures intercept
requests locally and do not contact Ark.

## Android smoke test

To smoke-test the APK on a disposable emulator with airplane mode on and
Wi-Fi off, run:

```sh
python tests/android-smoke.py --serial emulator-5554 build/GymTime-v1.2.1-local.apk
```

The smoke test covers picker search, outlet persistence, Entry only launch
and the offline error path.

## References

Public references:
- https://arkkies.com/portal/home
- https://arkkies.com/app.bundle.js
- https://developer.android.com/privacy-and-security/keystore
- https://developer.android.com/reference/android/webkit/WebView

## License

GymTime’s source code is available under the [MIT License](../LICENSE). The
historical launcher artwork in the v0.3.2 tree at `res/`, which incorporates the Ark Grit mark, is excluded
from that license.
