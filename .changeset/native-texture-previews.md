---
default: minor
---

# Preview textures without Java

`agent-minecraft preview texture` now runs natively. Scaling a local PNG or cropping an animation frame needs neither Java nor Minecraft files, and a texture ID downloads and verifies only the Minecraft client JAR instead of the full library classpath. Flat `preview effect` inputs, tick contact sheets and the shader worker for `effect` and `check` are also prepared directly by the CLI, with the same options and JSON output.
