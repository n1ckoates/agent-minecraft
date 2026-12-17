---
default: major
---

# Compact snapshots with refs and `inspect`

`snapshot` returns a smaller, reorganized JSON object. Each fact has one place. Sections are null when unavailable and optional fields are omitted at their defaults.

- `player` adds game mode, health, food, saturation, armor, XP, air, `grounded`, status effects and item cooldowns. `world` reports dimension, biome, weather and time of day. `hud` adds boss bars and the scoreboard sidebar alongside titles and the TAB list.
- Refs name things to act on: `@e` entities, `@b` the targeted block, `@w` screen widgets and `@s` slots. Refs last for the session and fail with `Stale ref` once their target is gone.
- `inventory` numbers player slots from one: `@s1`–`@s9` hotbar, `@s10`–`@s36` backpack, `@s37`–`@s40` armor and `@s41` offhand. Open screens list slots with their items and GUI bounds together.
- Chat history moved out of the snapshot. Read chat from `events`.
- `inspect @REF` shows details such as item tooltips, lore, durability, entity UUIDs, equipment and profiles, widget state and block state. `inspect X Y Z` replaces `block X Y Z`. `wait block` is unchanged.

Close running clients before upgrading. The client protocol version is now 3.
