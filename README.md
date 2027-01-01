<div align="center">

# Vanish

**A private Android messenger with end-to-end encrypted chats and calls, and a relay you host yourself.**

![Android 8.0+](https://img.shields.io/badge/Android-8.0%2B-1f2328)
![Kotlin](https://img.shields.io/badge/Kotlin-1.9-1f2328)
![Node.js relay](https://img.shields.io/badge/Relay-Node.js-1f2328)

</div>

No phone number, no email, no account. Messages are encrypted on the phone, and the relay only passes on sealed
envelopes. It is small enough to run on a spare Android phone.

## Features

- **Chats:** text, photos and replies, encrypted with the Double Ratchet
- **Calls:** peer-to-peer voice and video over WebRTC
- **Adding people:** by ID, one-time invite, or *Light Touch*, which pairs two phones using screen light and camera
- **Privacy on screen:** covered messages, private notifications, a built-in keyboard, and protection against overlays
- **Force Read:** a pattern behind the text makes messages hard to read from the side or to photograph
- **Per-chat control:** messages that delete themselves, a message limit, and hidden chats with a passkey
- **Guard:** asks for the fingerprint again when the way the phone is used looks unfamiliar

## Screens

<table>
  <tr>
    <td align="center" valign="top" width="33%"><img src="docs/images/chat-settings.png" width="230" alt="Chat settings: Vanish timer, message limit, Guard and Ghost mode per chat"><br><b>Chat settings</b><br><sub>Vanish timer, message limit, Guard and Ghost mode per chat</sub></td>
    <td align="center" valign="top" width="33%"><img src="docs/images/force-read.png" width="230" alt="Force Read: Hard to read from the side or in a photo"><br><b>Force Read</b><br><sub>Hard to read from the side or in a photo</sub></td>
    <td align="center" valign="top" width="33%"><img src="docs/images/covered.png" width="230" alt="Covered messages: Tap one to read it, and it covers itself again"><br><b>Covered messages</b><br><sub>Tap one to read it, and it covers itself again</sub></td>
  </tr>
  <tr>
    <td align="center" valign="top" width="33%"><img src="docs/images/random-words.png" width="230" alt="Random words: Hides a message behind a harmless word"><br><b>Random words</b><br><sub>Hides a message behind a harmless word</sub></td>
    <td align="center" valign="top" width="33%"><img src="docs/images/settings.png" width="230" alt="Themes and privacy: Seven themes, App Lock and screenshot blocking"><br><b>Themes and privacy</b><br><sub>Seven themes, App Lock and screenshot blocking</sub></td>
    <td align="center" valign="top" width="33%"><img src="docs/images/light-touch.png" width="230" alt="Light Touch: Pairs two phones with screen light and camera"><br><b>Light Touch</b><br><sub>Pairs two phones with screen light and camera</sub></td>
  </tr>
  <tr>
    <td align="center" valign="top" width="33%"><img src="docs/images/invite.png" width="230" alt="One-time invites: Expire by themselves and can have a PIN"><br><b>One-time invites</b><br><sub>Expire by themselves and can have a PIN</sub></td>
    <td align="center" valign="top" width="33%"><img src="docs/images/keyboard.png" width="230" alt="Built-in keyboard: Typing stays away from other keyboard apps"><br><b>Built-in keyboard</b><br><sub>Typing stays away from other keyboard apps</sub></td>
    <td align="center" valign="top" width="33%"><img src="docs/images/call.png" width="230" alt="Encrypted calls: Voice and video, directly between two phones"><br><b>Encrypted calls</b><br><sub>Voice and video, directly between two phones</sub></td>
  </tr>
</table>

<sub>Illustrations in the app's own design. All people and messages are made up.</sub>

## Architecture

```mermaid
flowchart TB
    subgraph A["Phone A"]
        UI["Screens"] --> ENG["Vanish Engine<br/>encrypts and verifies"]
        UI --> CALL["Call engine<br/>WebRTC"]
        ENG --> DB[("Encrypted<br/>database")]
        ENG --> NET["Transport"]
        CALL --> NET
    end
    NET <-->|"sealed envelopes"| R["Relay<br/>self-hosted"]
    R <--> B["Phone B"]
    CALL <==>|"direct encrypted call"| B
```

When someone is offline, the relay can wake their phone through Firebase. That signal carries no message and no sender.

| Part | What it does | Where |
| --- | --- | --- |
| **Screens** | Chat, calls, settings, themes and the built-in keyboard | [`ui/`](app/src/main/kotlin/com/example/vanish/ui) |
| **Engine** | Identities, sessions, encryption, invites and replay protection. The protocol code is plain Kotlin, so it is tested without a phone. | [`engine/`](app/src/main/kotlin/com/example/vanish/engine) |
| **Calls** | Signed call setup, media, and both people calling at once | [`call/`](app/src/main/kotlin/com/example/vanish/call) |
| **Transport** | Connection, sign-in, outbox and receipts | [`SocketHandler.kt`](app/src/main/kotlin/com/example/vanish/SocketHandler.kt), [`Outbox.kt`](app/src/main/kotlin/com/example/vanish/Outbox.kt) |
| **Relay** | Checks identities, forwards envelopes, and holds them in memory for up to 7 days while someone is offline | [`vanish-server/`](vanish-server) |

### How a message travels

```mermaid
sequenceDiagram
    participant A as Phone A
    participant R as Relay
    participant B as Phone B
    A->>R: Proves its identity (Ed25519)
    A->>A: Encrypts with a new key and pads the size
    A->>R: Sealed envelope
    R->>B: Forwards it, or waits until B is online
    B->>B: Verifies, decrypts, stores it encrypted
    B-->>A: Receipt, through the relay
```

## Security

| Purpose | Used |
| --- | --- |
| Messages | Double Ratchet, XChaCha20-Poly1305, HKDF-SHA256 |
| Identity and signatures | Ed25519, with a 60-digit number to compare |
| Key agreement | X25519; invites add ML-KEM-768 against future quantum computers |
| Calls | DTLS-SRTP, with signed call setup |
| Storage | SQLCipher, with keys protected by the Android Keystore |

**Known limits**

- No independent security audit yet. Don't rely on it where a mistake could put someone in danger.
- The relay can't read messages, but it does see who connects, when, and to whom they write.
- Calls are direct, so both people can learn each other's IP address.

## Getting started

**Relay** (a current Node.js version)

```sh
cd vanish-server
npm ci
npm start
```

It listens on `127.0.0.1:3000` and needs an HTTPS tunnel in front of it. The [relay guide](vanish-server/README.md) covers
tunnels and running it on an Android phone.

**App** (JDK 17 and the Android SDK)

1. Create a Firebase project for `com.example.vanish` and save its `google-services.json` in `app/`.
2. Add your relay to `local.properties`: `vanish.serverUrl=https://your-relay.example.com`
3. Build it:

```sh
./gradlew :app:assembleRelease
```

Release builds are signed with your local debug key. Use your own signing key before giving the app to others.

## Tests

```sh
./gradlew :app:testDebugUnitTest
cd vanish-server && npm test
```

They cover the encryption, attack attempts, calls, chat rules and the relay.
