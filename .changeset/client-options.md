---
default: minor
---

# Change client options

`agent-minecraft options` lists client options with their values and limits. `options NAME VALUE` changes one through the game's own settings and reports the new and previous values. It works in batches, e.g. `batch "options hideGui true" "options perspective third_person_front" "wait ticks 2" "screenshot front.png"`.

Supported options include `fov`, `gamma`, `guiScale`, `renderDistance`, `maxFps`, `graphicsPreset`, `clouds`, `particles`, `language`, `hideGui`, `perspective` and `resolution`, plus HUD, accessibility and movement toggles. Invalid values fail without changing anything. Game options and language persist in the session's `options.txt`. `hideGui`, `perspective` and `resolution` reset on launch, and `resolution` cannot change during a recording.
