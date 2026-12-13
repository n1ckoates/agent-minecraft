---
name: mcpreview
description: Preview Minecraft Java 26.4 builds, block states, items, textures and timed post effects offline with the mcpreview CLI. Use during visual development or pack diagnostics before a live client check.
---

# Minecraft previews

Run `mcpreview --help` for flags. If missing from PATH, try `~/Developer/mcpreview/mcpreview`. The first build needs JDK 25 and network access. Run from the project under review. Write images to an ignored build directory or scratch space outside the pack. Read warnings on stderr and inspect the PNG at the JSON result's `path`.

Choose the smallest preview that answers the question. Replace sample IDs, paths and coordinates with the project's own.

```sh
mcpreview texture block/stone build/pixels.png --scale 12
mcpreview block 'oak_stairs[facing=south]' build/stairs.png
mcpreview item demo:camera build/held.png --pack pack --view firstperson --cooldown 0.5
mcpreview model demo:item/camera build/model.png --pack pack
mcpreview world scene.tsv build/hall.png 0.5 64 19.5 180 -6 --feet --pack pack
mcpreview world scene.tsv build/finder.png 0.5 64 19.5 180 -6 --feet --pack pack --effects demo:grade,demo:finder
mcpreview effect demo:flash build/hall.png build/timing.png --pack pack --ticks 0,2,5,9,15,30
mcpreview check --pack pack
```

- Use a pack root or zip. Item IDs address `items/`, raw model IDs address `models/`. Compare `turntable`, `gui`, `firstperson`, `thirdperson` or `head` as appropriate. `--flag` enables custom model data flag 0. Cooldown goes from 1 to 0.
- Use a saved world or dimension for absolute coordinates, a vanilla structure NBT or Sponge schematic for local coordinates, or TSV rows of X, Y, Z, block state and optional light separated by tabs. World arguments are eye X Y Z yaw pitch. `--feet` adds 1.62 to Y. Yaw 0 faces +Z, 180 faces −Z, positive pitch looks down. Check framing with `--fullbright`, then judge lighting without it. Raise `--distance` if clipped.
- For depth-sensitive shaders use `world --effects`. PNGs supply flat depth. For a reveal, pass `--switch second.png --at 2` to `effect` with a same-size image. Multiple ticks keep history and produce a labelled sheet. After shader edits, check the pack and compare Vulkan (default) with `--backend opengl`.
- Report what was rendered offline. The CPU scene omits entities, weather and block entity details. Poses and lighting are approximate. Pack checks cover metadata, models, item definitions and post effects. Use a real client for interactions, actual visibility, animation timing or final rendering confirmation.
