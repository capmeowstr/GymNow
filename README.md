# GymTime

**Book your current Ark Grit gym slot in one tap.** GymTime checks for an existing booking first, then opens Ark’s entry page.

[**Download APK v0.3.2**](https://github.com/capmeowstr/GymNow/releases/download/v0.3.2/Gym_Now_v0_3_2.apk) · [Release notes](https://github.com/capmeowstr/GymNow/releases/tag/v0.3.2) · [Setup guide](docs/guide.md#first-launch)

Android 8.0+ · Ark Grit account and eligible subscription required · Unofficial

## Booking end time

> **Booked until 8:30 PM SGT**

The v0.3.5 source build shows this line in the header after **Book now** or **Entry only** verifies a current booking. Overnight slots show the date.

## Entry only

Already booked? In the **v0.3.4 source build**, open **Account → Add Entry only to home screen**. Tap the shortcut at the gym to open Ark’s Remote Entry for your current booking. You can tap **Book now** separately when you need to reserve a slot.

[![Entry only design preview showing the Android shortcut, a current booking ready for Remote Entry, and the message after a slot ends](docs/entry-only-preview.png)](docs/guide.md#entry-only)

*Illustrated feature preview.*

## Outlet coverage (source only)

The latest source picker lists all **19 Ark Grit outlets** shown on Ark's official website. Nine have verified booking IDs and retain one-tap booking. For the other ten, the picker labels them **Ark portal** and opens the official Ark website for manual selection and booking rather than guessing an outlet ID.

**The linked signed v0.3.2 APK has not been rebuilt** and still contains the older nine-outlet picker. This source change is not yet an installable update. No live booking for the ten newly listed outlets has been verified.

## One-tap booking

[![Animated walkthrough showing how to choose an Ark Grit branch, tap Book now, and reach the entry step](docs/booking-walkthrough.gif)](docs/booking-walkthrough.gif)

*The walkthrough uses screenshots from a clean Android emulator. The final entry step is illustrated.*

## Features

- **One-tap booking.** Reuse your current booking or reserve the current slot at your chosen branch.
- **Entry shortcut.** Open Ark’s Remote Entry and tap **Unlock** when you reach the door.
- **Stay signed in.** Use the existing website session or opt in to saving your Ark login on the device.

## Quick start

[![Four-panel GymTime comic showing Use website, the Gym picker, Ark sign-in and Book now](docs/gym-now-quick-start.png)](docs/gym-now-quick-start.png)

[Install and update](docs/guide.md#install-the-apk) · [Build from source](docs/guide.md#build-from-source) · [Privacy](docs/guide.md#credential-storage-and-privacy) · [MIT license](LICENSE)
