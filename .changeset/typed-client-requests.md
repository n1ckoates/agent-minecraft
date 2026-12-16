---
default: major
---

# Restart live clients when upgrading

Before upgrading, run `agent-minecraft close` for the default session and `agent-minecraft --session NAME close` for each named session. Launch them again after upgrading.

The CLI and live client now exchange typed JSON requests. Older clients and CLIs cannot use the new protocol. Command syntax and batch input are unchanged. The client now validates arguments before checking game state, so the first error you see may change. Malformed requests receive an error reply.
