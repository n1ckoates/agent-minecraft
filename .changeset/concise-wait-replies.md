---
default: major
---

# Return concise wait and action replies

Successful waits return `ok`, `tick`, `cursor` and the matched `event`, `entity`, `block`, `item`, `position` or `frame` instead of a full snapshot. Run `snapshot` afterwards, or in the same batch, for full state. Action acknowledgements and screenshots now include the event `cursor`.
