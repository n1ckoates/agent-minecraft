---
default: patch
---

# Validate pack references in Go

Pack checks now report missing references alongside Minecraft codec and shader errors. The reference checker requires strict JSON and reads at most 64 MiB per resource.
