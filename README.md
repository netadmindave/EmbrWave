# Embr Wave (1st gen) — no-login app

A replacement Android app for the **first-generation Embr Wave** wristband. It talks to the Wave directly over
Bluetooth LE. No account, no internet permission, no ads, no tracking.

The official "Embr Wave 1: Thermal Wellness" app now blocks itself with a "please update" screen even on its latest
version, so this app re-implements the Bluetooth protocol from the official app (v1.7.1).

## Features

- Live status: session state, level, elapsed time, skin, plate and heat-sink temperatures, battery/charging
- Cool and Warm buttons that act exactly like the two halves of the light bar (tap or hold), plus Stop session
- Session presets (Quick, Essential, Relax, Hot Flash, Extended, Fall Asleep, All Night) with adjustable intensity
- Settings: light-bar brightness, warm-only / cool-only / both, extra heat, °F/°C, keep screen on
- Reconnects automatically; a Bluetooth log in the Device section for troubleshooting

## Pairing

If the Wave was already paired with the phone (by the old app), it connects on its own. Otherwise tap
**Pair a Wave**, turn the Wave off, hold the middle of the light bar for 4–5 seconds and release; it flashes green
in pairing mode.

## Protocol notes

| Service | UUID |
|---|---|
| Wristify (live data + buttons) | `00009001-1112-EFDE-1523-725A2AAB0123` |
| Feature (settings) | `00009003-1112-EFDE-1523-725A2AAB0123` |

Characteristics are `0000XXXX-1112-EFDE-1523-725A2AAB0123`. Temperatures are int32 little-endian in milli-°C.

| XXXX | Name | Encoding |
|---|---|---|
| 1001 | Skin temp | int32 m°C, notify |
| 1002 | Heat-sink temp | int32 m°C, notify |
| 1003 | Target temp | int32 m°C |
| 1005 | Waveform | uint8 (warm 0,1,4,6 · cool 2,3,5,7), notify |
| 1006 | Battery | int8 %, −1 charging, −2 charged, notify |
| 1007 | State | uint8 (0/1/5/6/7/9 idle, 2/10 ramping, 3/4 active, 8 overheated, 11 resting), notify |
| 1008 | Offset (plate) temp | int32 m°C, notify |
| 1009 | Button control | write `00 00 01 80` warm down, `00 00 11 80` warm up, `00 00 00 80` cool down, `00 00 10 80` cool up, `00 00 00 20` stop |
| 1011 | Timer | uint16 seconds, notify (fw 26+) |
| 1020 | Firmware version | uint32 |
| 1022 | Device ID | bytes, reversed |
| 7001 | Temp mode | uint8: 0 both, 1 cool only, 2 warm only |
| 7002 | LED brightness | uint8: 0 bright, 1 dim, 2 off |
| 7003 | Max heating offset | int32 m°C: 40000 normal, 41750 extra heat |
| 7007 / 7008 | Customization | write 7007 = `[waveform u32][param u32]`, then 7008 = value u32. Waveform 6 = warm, 7 = cool; param 1 = duration code (0x80 quick, 0x81 extended, 0x82 sleep, 0x83 essential, 0x84 relax, 0x86 hot flash, 0x87 all night), param 2 = intensity 1–5, param 3 = temp offset m°C |

## Building

Pushing to `main` builds the APK with GitHub Actions and attaches it to a `build-N` release. With the
`SIGNING_KEYSTORE_B64`, `SIGNING_PASSWORD` (and optional `SIGNING_ALIAS`, default `embrwave`) secrets set, the build is
release-signed; without them it falls back to a debug-signed APK.

## License

MIT
