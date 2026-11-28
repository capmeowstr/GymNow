# GymTime

GymTime is an unofficial Android app for booking the current slot at your Ark Grit gym. It covers all 19 outlets and opens Ark's entry page when you have a booking.

[**Download GymTime v1.2.1**](https://github.com/capmeowstr/GymNow/releases/download/v1.2.1/GymTime-v1.2.1.apk) · [Release notes](https://github.com/capmeowstr/GymNow/releases/tag/v1.2.1) · [User guide](docs/guide.md)

Android 8.0 or later · Eligible Ark subscription required

## Get started

1. Install the APK. If Android asks, allow installs from the app you used to open it.
2. Choose your outlet, then tap **Sign in to Ark** if needed.
3. Tap **Book now**. GymTime reuses an existing booking at that outlet or books the current slot. At the gym, tap **Unlock** on Ark's entry page.

**Coming from v0.3.2?** Uninstall it first, then install v1.2.1. The signing key changed, so Android requires a fresh install. You'll need to choose your gym and sign in again.

Use **Entry only** to check an existing booking without reserving a slot. Use **Open Ark website** to check or book manually.

<details>
<summary>All 19 Ark Grit outlets</summary>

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

</details>

## Privacy

Sign in on Ark's website inside the app. Saving your login is optional under **Account**. Saved credentials are encrypted on your phone using Android Keystore. GymTime has no analytics or separate account server.

[Privacy details](docs/guide.md#credential-storage-and-privacy) · [Build from source](docs/guide.md#build-from-source) · [MIT License](LICENSE)

## Illustrated guide

[![Entry only shortcut and Ark Remote Entry screen](docs/entry-only-preview.png)](docs/entry-only-preview.png)

**Original quick-start comic (v0.3.2)**

The current app opens the gym picker first. Use the steps above for v1.2.1.

<a href="docs/gym-now-quick-start.png">
  <img src="docs/gym-now-quick-start.png" alt="Stick-figure tutorial showing how to choose a gym, sign in, and book an Ark Grit slot" width="440">
</a>
