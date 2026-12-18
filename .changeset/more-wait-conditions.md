---
default: minor
---

# Wait for frames, landing and stillness

`wait frame` waits for the next rendered frame, `wait grounded` for the player to stand on the ground and `wait stationary` for the player to stay still for a tick. Every wait except `wait ticks` accepts `--timeout MS` up to 60000. Item, world, screen, entity, effect and block waits accept `--gone`.
