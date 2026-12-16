# Freefall for Android

Talk, it taps: a Skydive-style agent for your phone. Start Live and just
talk. Gemini Live watches your screen and works your apps while you speak:
it taps, types, scrolls, opens apps and draws on screen to show you where.

Built for the Pixel (Android 12 or newer). It uses your own Google API key,
so there's no subscription.

## What it does

| | |
|---|---|
| **Live** | The mic and the screen (one frame a second) stream into Gemini Live, which acts while you talk. |
| **Hands** | Tap, long-press, double-tap, type, clear, scroll, swipe, back/home/recents/notifications, `open "App"`, all through Android accessibility. |
| **Named targets** | The model says `tap @"Send"`, never coordinates. Freefall finds it in the accessibility tree; when the tree has nothing (games, canvases), a quick Gemini vision call finds it in the screenshot. |
| **Draws** | Circles, boxes, arrows, numbered steps, labels and answer cards over any app. |
| **Asks first** | Sending, paying, buying, deleting, posting and calling stop for a *Do it / Don't* card. No answer counts as no. |
| **Never** | Never types into a password field, never reads one, and never draws over one. Apps that block screenshots (most banking apps) stay black to it. |
| **Stop** | Volume down twice, a long press on the bubble, or Stop in the notification. |
| **Action speed** | Deliberate, Balanced or Fast. |
| **Custom instructions** | For example "Reply in Hinglish. I use WhatsApp and Chrome." |
| **Timing** | Milliseconds from when you stop talking to the first action. |

## Install

1. On your phone, open **https://github.com/kalpanikp/Freefall-Android/releases/latest/download/Freefall.apk** and install it (allow your browser to install apps when asked). Every build on `main` is published on the Releases page.
2. Open Freefall and follow the setup:
   - **Allow restricted settings:** App info → ⋮ → *Allow restricted settings*. Android requires this for accessibility apps installed outside the Play Store.
   - **Accessibility → Freefall → On.**
   - Allow the microphone and notifications.
   - Paste your Google API key from aistudio.google.com. It's encrypted in the phone's keystore.
3. Start Live from the app, the floating bubble, the **Freefall Live** Quick Settings tile, or the accessibility button.

**Updates installing over each other:** add two repo secrets once,
`FREEFALL_KEYSTORE_B64` (a base64 keystore with alias `freefall`) and
`FREEFALL_KEYSTORE_PASSWORD`. Without them every build is signed with a fresh
debug key, so you'd have to uninstall before installing a new build.

## How it's built

```
app/src/main/java/com/freefall/android/
  agent/        plain Kotlin, unit-tested on the JVM
    GeminiLive  BidiGenerateContent WebSocket: setup, realtime audio/video, tool calls,
                context compression, session resumption across goAway
    Agent       runs act/find/check/say/draw through the safety gate
    Lines       the phone command language (tap @"x", type, press, scroll, open ...)
    Resolver    "second result", "Send button" → an element in the tree
    Safety      confirm before send/pay/delete/post; never type passwords
    Draw, Pace, Prompt, Vision
  device/       Android
    FreefallAccessibility  tree, screenshots, gestures, text, volume-down-twice
    LiveSession            mic → Gemini, frames → Gemini, tool calls → Agent
    Overlay                companion dot, drawings, pills, bubble, confirm card
    LiveService            foreground service (microphone) with Stop
    LiveTile, StartLiveActivity, Store
  ui/MainActivity          setup checklist, Live button, conversation, settings
```

`./gradlew testDebugUnitTest` runs the agent tests, including a full Live
loop against a fake Gemini Live WebSocket server.

## Limits

- It's sideloaded and uses accessibility to act. Google Play would most likely reject an app like this.
- Gemini Live takes video at one frame a second, so very fast screens may be a frame behind.
- Banking and other apps that block screenshots are invisible to it.
- Touching the screen only takes over reliably in apps that report touches to accessibility. Volume down twice always stops it.

The live prompt, tool design and Gemini Live session handling are adapted from
[Freefall](https://github.com/walidboulanouar/freefall) (MIT). This app isn't
affiliated with OpenAI or Google.
