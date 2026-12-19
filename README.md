# WearNFC (TENG modified edition)

> **Original author: [gohj99](https://github.com/gohj99) — original project: [gohj99/WearNFC](https://github.com/gohj99/WearNFC)**
> **Modified and maintained by: TENG**
> Based on WearNFC by gohj99. Like upstream, this edition is licensed under the **GNU General Public License v3.0 (GPL-3.0)**. See [LICENSE](LICENSE).

WearNFC is an NFC card manager and emulator for Wear OS watches, consisting of a watch app and an Android phone app. Read a supported card with the phone, save it to the watch, and switch between cards from the phone, watch UI, or a Wear OS Tile.

[简体中文说明](README.zh-CN.md)

## Required watch module

> [!IMPORTANT]
> The watch must have [`galaxy_watch_nfc_provide`](https://github.com/gohj99/galaxy_watch_nfc_provide/) installed and working before WearNFC can emulate a card. The module is a separate project and is not bundled here.

Install the module through KernelSU, BakaSU, or another root manager, and grant root access to WearNFC on the watch. The phone app does **not** require root.

## Differences from upstream

- **New transport layer**: no longer depends on Wear OS Data Layer, Google Play services, or a Wear OS companion pairing. Phone and watch communicate directly over LAN (foreground service on the watch, HTTP requests, UDP auto-discovery, plus a manual `IP:port` entry).
- **Bluetooth channel**: the watch exposes an RFCOMM service; after the phone and watch are paired in system Bluetooth, the phone discovers the paired watch and keeps a persistent Bluetooth connection. When Bluetooth is unavailable or not paired, it falls back to LAN automatically.
- **More card types**:
  - NFC-A cards with 4 / 7 / 10-byte UIDs. 7/10-byte cards are saved as UID cards by default; if the tag exposes MIFARE Classic, memory reading is also attempted.
  - NDEF tags (NFC Forum Type 2 and Type 4; raw NDEF messages up to 1022 bytes) are saved as `NDEF 标签` cards.
- **NDEF tag emulation**: when an NDEF card is active, the watch `HostApduService` answers readers using the NFC Forum Type 4 Tag protocol (CC file `E103`, NDEF file `E104`), allowing emulation of NDEF content such as Bluetooth pairing records (the reader must support Type 4 NDEF).
- **MIFARE improvements**: keeps 4-byte UID MIFARE Classic 1K/4K memory reading; text dump import accepts 4 / 7 / 10-byte UID metadata.
- **UI tweaks**: the watch illustration on the phone connection/add pages now uses a round watch face; cards display their UID and type directly; phone `minSdk` lowered to 26 (Android 8+).
- **About page**: credits the original author gohj99 and notes modification by TENG.

## Features

- Read a card with the phone's NFC reader and send it to the watch over LAN or Bluetooth.
- Store card metadata and raw dump / NDEF data on the watch.
- Add, edit, delete, and select cards from the phone.
- Add cards directly on the watch, switch cards, and restore the original NFC configuration.
- Wear OS Tile for quickly switching to the next saved card.

## Requirements

- A Wear OS watch with NFC supported by `galaxy_watch_nfc_provide` (watch `minSdk 30`).
- The module installed/enabled on the watch and root granted to WearNFC.
- An Android phone with NFC (phone `minSdk 26`, Android 8.0+).
- Phone and watch on the same Wi-Fi (LAN mode) or paired via system Bluetooth (Bluetooth mode).
- Google Play services and Wear OS companion pairing are no longer required.

## Supported cards and limits

| Card | Support |
| --- | --- |
| NFC-A, 4-byte UID | Supported; MIFARE Classic 1K/4K memory is read when accessible (default key, all-zero key, `A0 A1 A2 A3 A4 A5`) |
| NFC-A, 7 / 10-byte UID | UID emulation; MIFARE memory is attempted when the tag exposes MifareClassic, otherwise UID only |
| NDEF tags (Type 2 / Type 4) | Raw NDEF message (≤1022 bytes) read; watch serves it as a Type 4 NDEF tag |
| Bank / CPU / DESFire cards | No application data cloning; UID emulation at most |

**Important limit**: for ordinary cards, the watch mainly fixes `LA_NFCID1` through the NXP configuration, so it **emulates the UID only, not MIFARE Classic sector data or keys**. Readers that only check the UID may work; readers requiring sector reads or key authentication will not. NDEF cards additionally use HCE for Type 4 NDEF responses, but this is not a full NTAG memory emulation either.

Dump formats:

- MIFARE Classic 1K: 1,024 bytes (16 sectors × 4 blocks × 16 bytes)
- MIFARE Classic 4K: 4,096 bytes
- NDEF tag: raw NDEF message bytes
- Maximum saved cards: 100

## Getting started

### 1. Prepare the watch

1. Install and enable [`galaxy_watch_nfc_provide`](https://github.com/gohj99/galaxy_watch_nfc_provide/).
2. Grant root access to WearNFC in your root manager.
3. Install and open the watch APK once and confirm the module is available in emulation settings.

### 2. Install the phone app

Install and open the phone APK. It first tries a paired Bluetooth watch; otherwise it discovers the watch on the same Wi-Fi network. A manual `IP:port` entry is available on the connection page (HTTP port `8765`, UDP discovery port `8766`).

### 3. Add and use a card

1. Tap "添加卡片" on the phone and hold the card against the phone's NFC antenna.
2. Name the card and save it to the watch.
3. Tap "设为当前卡片" to apply it to the watch.
4. Switch cards from the watch app or the Wear OS Tile.
5. Select "原始 NFC" to stop emulation and restore the original configuration.

## Building from source

The project contains `mobile`, `wear`, and `shared` Gradle modules (Kotlin, Jetpack Compose). The watch app runs a `LanSyncService` for LAN and Bluetooth sync.

```bash
./gradlew :mobile:assembleDebug :wear:assembleDebug :shared:test
```

Release builds accept signing credentials through environment variables:

```bash
export KEYSTORE_PATH=/path/to/your-release.jks
export KEY_STORE_PASSWORD=...
export ALIAS=...
export KEY_PASSWORD=...
./gradlew :mobile:assembleRelease :wear:assembleRelease
```

Install the mobile APK on the phone and the wear APK on the watch. Both APKs must use the same `applicationId` and signing key.

## Project structure

```text
mobile/   Phone app: NFC reading, card editing, LAN/Bluetooth communication
wear/     Watch app: card storage, NFC module control, HCE NDEF emulation, LAN/Bluetooth service, Tile
shared/   Shared card models, NDEF/MIFARE readers, Bluetooth and request protocols
```

Card metadata is persisted with DataStore on the watch; dump/NDEF files live in the app-private `files/ic/` directory, and active NDEF data is synced to `files/hce/ndef.bin`.

## Troubleshooting

### Phone reports the NFC module is unavailable

Confirm the module is installed/enabled and WearNFC has root access. If WearNFC was just reinstalled over a previous install, restart the root manager once so it refreshes the new app UID profile.

### Phone cannot connect to the watch

Make sure both apps have been opened at least once. Bluetooth mode requires pairing the watch in system Bluetooth first; LAN mode requires the same Wi-Fi network, or enter the watch IP manually.

### A card reads only its UID

The card may not expose MIFARE Classic memory or NDEF, or its sectors use unknown keys.

## License

This project is licensed under the **GNU General Public License v3.0 (GPL-3.0)**. See [LICENSE](LICENSE).

Original project copyright belongs to [gohj99](https://github.com/gohj99); modifications in this edition are maintained by TENG and released under the same GPL-3.0 license.
