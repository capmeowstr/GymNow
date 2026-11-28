# GymTime

GymTime is an unofficial Android app for booking the current slot at your Ark Grit gym. It checks for an existing booking before reserving a slot and opens Ark’s Remote Entry when it finds one.

[**Download the stable Android APK (v0.3.2)**](https://github.com/capmeowstr/GymNow/releases/download/v0.3.2/Gym_Now_v0_3_2.apk) · [Release notes](https://github.com/capmeowstr/GymNow/releases/tag/v0.3.2) · [Full guide](docs/guide.md)

[**GymTime v1.2.1 beta**](https://github.com/capmeowstr/GymNow/releases/tag/v1.2.1) includes the searchable 19-outlet picker. It requires a fresh install when coming from v0.3.2. Uninstalling v0.3.2 clears its saved gym, sign-in session, and saved password from the device.

## Install and book with v0.3.2

1. Download the APK on Android 8.0 or later. If prompted, allow APK installs from the app you used to open the file.
2. Open the app (labelled **Gym Now** in v0.3.2) and choose **Use website** or opt in to saving your Ark login. Tap **Gym** and choose your branch before signing in.
3. Sign in to Ark and tap **Book now** if booking has yet to start. You need an Ark account and a subscription that covers your branch.
4. At the gym, tap **Unlock** on Ark’s Remote Entry page.

![GymTime booking demonstration showing the gym picker and the Book now button](docs/booking-walkthrough.gif)

The demonstration uses Android emulator screenshots with an illustrated entry step.

## Outlet coverage

The published v0.3.2 APK offers one-tap booking at Bishan, Choa Chu Kang, Geylang West, Hougang 423, Jurong West 722 and 724, Keat Hong, and Serangoon North 533 and 534.

The v1.2.1 beta opens the searchable 19-outlet picker before sign-in. After choosing a gym, use **Sign in to Ark** if needed and tap **Book now** when ready. It includes an **Entry only** shortcut and shows booking end times in Singapore time. The stable download is still v0.3.2.

<details>
<summary>All 19 Ark Grit outlets in v1.2.1 beta</summary>

| Outlet | Booking ID |
| --- | --- |
| Bishan | AGRBIS01 |
| Bishan North | AGRBSN01 |
| Buangkok | AGRBGK01 |
| Choa Chu Kang | AGRCCK01 |
| Downtown East | AGRDTE01 |
| Farrer Park | AGRFRP01 |
| Fuchun | AGRFCN01 |
| Geylang West | AGRGYL01 |
| Hougang 422 | AGRHUG02 |
| Hougang 423 | AGRHUG01 |
| Jurong Spring CC | AMOJSC01 |
| Jurong West 722 | AGRJUR01 |
| Jurong West 724 | AGRJUR02 |
| Keat Hong | AGRKHG01 |
| Marymount | AGRMRM01 |
| Serangoon North 533 | AGRSRN02 |
| Serangoon North 534 | AGRSRN01 |
| Telok Ayer | AGRTLA01 |
| Woodlands | AGRWDL01 |

Ark’s web app calls Geylang West “Geylang” and uses the existing Jurong Spring CC ID from its Ark Move days. [Official Ark web client](https://arkkies.com/app.bundle.js) · [Ark Grit locations](https://join.arkkies.com/arkkies/arkgrit/)

</details>

## Privacy and licence

GymTime uses your Ark session. If you choose to save your login, GymTime encrypts it on the device using Android Keystore and sends login requests directly to Ark over HTTPS. The app has no analytics or separate account server. You can forget the saved password or sign out from **Account**.

GymTime is unofficial and is not affiliated with Ark Grit. The source code is available under the [MIT License](LICENSE). The historical v0.3.2 launcher artwork is excluded from that licence.

[Privacy and credential storage](docs/guide.md#credential-storage-and-privacy) · [Build from source](docs/guide.md#build-from-source)
