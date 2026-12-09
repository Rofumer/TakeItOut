## 1.2.1

### Fixed

- **Litematica Easy Place right-click blocking.** Right-clicking a schematic block out of reach or with a missing material (triggering `Action prevented by the Easy Place mode`) no longer leaves TakeItOut stuck waiting for an item and blocking all further right-click block interactions until reconnect.
  - Easy Place integration now checks whether **Auto Take Out** is actually enabled before intercepting placements or running pick-block.
  - Waiting state is only entered when an asynchronous item request (from a shulker box or linked world container) is actually in flight, and is cleared automatically on every client tick if Easy Place is disabled, Auto Take Out is turned off, the request fails, or the world changes.
  - Raytracing and interaction range in the Easy Place and right-click pick-block hooks now match Litematica's valid block range and respect vanilla blocks in front of the schematic, instead of intercepting blocks behind chests, beds, or other interactable blocks.

### Requirements

- Minecraft 26.3
