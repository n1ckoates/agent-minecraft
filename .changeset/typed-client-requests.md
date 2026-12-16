---
default: patch
---

# Send typed requests to live clients

The CLI now sends typed requests, with structured batches and waits, to clients from this release. It still talks to clients that were already running from an earlier release, and updated clients still accept commands from earlier CLIs. The client checks invalid arguments before checking game state, which may change which error appears first. Malformed requests now get an error reply instead of a dropped connection.
