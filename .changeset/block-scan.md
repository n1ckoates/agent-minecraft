---
default: minor
---

# Scan live regions

Use `scan [ID] --radius N` or explicit `--from` and `--to` corners to read loaded blocks, including those behind walls. Scans skip layers outside build height, group adjacent states and count only positions in unloaded chunks as `unknown`.
