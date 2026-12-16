---
default: patch
---

# Send typed requests to live clients

The CLI now sends typed requests, with structured batches and waits, to clients from this release. It no longer talks to clients from earlier releases, and updated clients no longer accept commands from earlier CLIs. Close running live clients with `agent-minecraft close` before upgrading, then launch them again. The client checks invalid arguments before checking game state, which may change which error appears first. Malformed requests now get an error reply instead of a dropped connection.
