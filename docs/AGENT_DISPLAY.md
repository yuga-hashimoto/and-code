# Agent display: run agent apps in the background

With **Run agent apps in the background** on, the apps an agent opens through the `and-code-android` tools run on an invisible virtual display. You keep using your own screen while the agent launches, reads, taps and screenshots its app. The agent's tools never read or touch your screen in this mode, apart from reading the name of the app in front of you, so the agent does not move that app away from you and can tell when a permission dialog is waiting.

The setting is off by default, and only you can turn it on: it is not exposed to the agent's settings tools.

## Requirements

- Android 11 (API 30) or later.
- **Let the agent control this Android device** turned on.
- **Wireless Debugging** connected in AndCode (Settings → Wireless debugging (ADB)). The display needs a Wi-Fi network; Wireless Debugging does not work while the phone is its own hotspot.
- The AndCode Accessibility Service enabled, for snapshots, taps, text input and screenshots.

The setting row says which requirement is missing, and shows the display's state ("Running (display N)", "Starting…", "Not running: <reason>").

## How it works

- **The helper.** AndCode ships a small helper (the `:agentdisplay` module, built from source into the APK). Over Wireless Debugging it pushes the helper to `/data/local/tmp/andcode-agent-display.apk` and starts it as the `shell` user with `app_process`. The helper creates the virtual display.
  - The helper's files are readable only by `shell` (directory `700`, files `600`).
  - Everything that runs the helper's file (start, stop, and a ping sent through a guest shell) first checks its SHA-256 against the copy inside AndCode. The usual ping goes straight to the running helper's socket and runs nothing from that file.
- **Keepalive.** AndCode pings the helper every 10 seconds. With no ping for 30 seconds (AndCode killed, Wireless Debugging dropped), the helper releases the display and exits by itself. Apps still open on the display are closed with it, rather than moved onto your screen.
- **Tool routing.** While the display is running:
  - `android_launch_app` and `android_open_url` start the app on the agent display (`am start --display N`).
  - `android_ui_snapshot`, `android_ui_tap`, `android_ui_swipe` and `android_ui_input_text` read and act on that display's windows only.
  - `android_ui_global_action`: `back` works on the agent display. `home`, `recents`, `notifications` and `quick_settings` are refused, because the agent display has no home screen and the others only exist on your screen.
  - `android_adb_screenshot` captures the agent display through the Accessibility Service, never your screen.
- **No fallback.** If the display is not running, or nothing is open on it, the UI tools return an error that says why. They never fall back to your screen.

## Things to know

- **One task per app.** Android keeps one task per app. If you open an app on your own screen while the agent has it on the agent display, Android moves it to your screen, and the agent's tools report that the app moved. For the same reason the agent cannot launch an app that is in front on your screen.
- **Keyboard focus.** On supported devices, the agent display keeps its own focus so you can continue typing while the agent taps. If Android does not grant independent focus or allows the display to take top focus, the helper falls back to restoring focus to your app about every quarter of a second. On these devices, including Android 12, a tap can still close the keyboard and interrupt text composition.
- **Permission dialogs** an app asks for may open on your screen. The snapshot then carries a note so the agent asks you to answer it.
- **Secure apps.** Apps that block screenshots (`FLAG_SECURE`) come out black, and the screenshot result says so. Sensitive apps on AndCode's blocklist are refused on the agent display just as on your screen, and the tools do not work while the phone is locked.
- **Reading right after an action.** A snapshot or screenshot that the agent sends together with a tap, a launch or another action waits until the screen has changed and settled, for about two seconds at most. The same goes for your own screen when the background mode is off.
- **Text input** uses accessibility "set text", so apps that only accept keyboard (IME) input may not take typed text.
- **Cost.** While AndCode's own adb server is up, a ping is one message through it and starts no program; otherwise it is a short adb command. The display stays up while the setting is on, even when no agent is working; turn the setting off when you do not need it.

## Tested on

Samsung Galaxy F41 (SM-F415F), Android 12. Reports from other Android versions and vendors are welcome in issue #584.
