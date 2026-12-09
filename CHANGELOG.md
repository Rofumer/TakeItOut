# Changelog

## 1.2.2

### Fixed

- **Litematica-Printer-Hana (RC10+) auto-takeout.** Restored automatic item extraction from shulker boxes and linked world containers while printing with Litematica-Printer-Hana.
  - Hana's `TakeItOutAdapter` only observes `TakeitoutClient.awaitingStack` without sending extraction requests itself; TakeItOut now hooks `TakeItOutAdapter.request(MaterialRequest)` to initiate the extraction once per request token when Auto Take Out is enabled.
  - Works across all Hana modules using `MaterialRequestCoordinator` (print, fluid removal, fill, cover, bedrock), while keeping BiliXWhite printer compatibility unchanged.

## 1.2.1

### Fixed

- **Litematica Easy Place right-click blocking.** Right-clicking a schematic block out of reach or with a missing material (triggering `Action prevented by the Easy Place mode`) no longer leaves TakeItOut stuck waiting for an item and blocking all further right-click block interactions until reconnect.
  - Easy Place integration now checks whether **Auto Take Out** is actually enabled before intercepting placements or running pick-block.
  - Waiting state is only entered when an asynchronous item request (from a shulker box or linked world container) is actually in flight, and is cleared automatically on every client tick if Easy Place is disabled, Auto Take Out is turned off, the request fails, or the world changes.
  - Raytracing and interaction range in the Easy Place and right-click pick-block hooks now match Litematica's valid block range and respect vanilla blocks in front of the schematic.

## 1.2.0

### Added

- `Refill Fireworks` (on by default, needs Auto Take Out): when the last firework rocket in the main hand
  or the off hand is used, the hand is refilled from the inventory, a shulker box in the inventory, or a
  linked world container. Vanilla consumes the rocket only on the server, so Tweakeroo hand restock never
  saw the hand go empty and could not refill it. Off-hand refills arrive in the main hand first and are
  moved to the off hand; the item that was held goes back into the main hand.
- Litematica-Printer-Hana support. Hana has its own TakeItOut integration and requests materials itself.

### Fixed

- The game no longer crashes on startup with Litematica-Printer-Hana installed. Hana uses the same mod id
  as the BiliXWhite printer (`litematica-printer`), so TakeItOut applied its printer mixin to a class Hana
  does not have. The printer mixins are now only applied when that printer's `ModuleManager` is present.

## 1.1.29

### Added

- Added `Return To Container When Full` (off by default): when the inventory is completely full and a new
  material is needed, the material taken longest ago is sent back into the exact linked container it came
  from, and the new material is taken in the same server-side operation, so vanilla inventory syncing
  cannot race between the two.
  - The origin container of every taken item is tracked per session only; nothing is written to disk and
    the tracking is dropped on world/server change.
  - The item being requested, tools, shulker boxes, and ender chests are never returned. The stack in hand
    can be returned, so a Pick Block swap sends the held material home instead of into the new source.
  - If the home container is full only because an earlier take pushed a foreign item into it, the held
    stack swaps places with that item, and the foreign item moves on into the container the new material
    is taken from.
  - Only stacks that fit completely into the target container are moved, so a slot is really freed;
    anything that does not fit stays in the inventory and is never dropped on the ground.
  - The server re-validates the target container (dimension rules, block type, loaded chunk) and
    recomputes the amount itself instead of trusting the client.
  - Items with custom components and shulker boxes are matched including their components, so the wrong
    item is never sent back.
- Added a server-features handshake packet. The server announces support on join; an updated client
  against an older server simply keeps the feature switched off and uses the original request packet, and
  an older client against an updated server is unaffected.
- Litematica Printer fluid removal is refilled automatically: when the printer runs out of the configured
  fill blocks (sand by default) while drying fluids, TakeItOut takes more from a shulker in the inventory
  or from linked world containers, trying every configured fill item.

### Fixed

- `Box Select Creates New Group` is now saved to `config/takeitout.json` and survives a restart. It was
  only listed in the settings screen, never in the list the config handler reads and writes.

## 1.1.28

### Fixed

- Material lists could not be opened with Litematica 0.29.1, which changed the signature of
  `MaterialListUtils.getMaterialList`. The integration now works with both the old and the new signature.

## 1.1.18

### Added

- Added a `Sort: Name` / `Sort: Count` toggle to the TakeItOut item list screen.
- Applied the selected item sorting mode to both `All Items` and linked-container contents popups.
- Persisted the selected item sorting mode in the client settings.
- Added Litematica material list integration for linked world containers:
  - linked container contents are requested when the material list opens or refreshes;
  - returned container item counts are added to Litematica's available material counts;
  - the material list refreshes after the server response arrives.
- Added cross-dimension linked container support within the same world/server.
- Added a server config file, `takeitout-server.json`, for controlling linked-container exchange:
  - `linked_container_exchange_mode`: `disabled`, `same_dimension`, or `cross_dimension`;
  - `linked_container_scan_limit`: maximum linked containers scanned per server request;
  - `allowed_exchange_dimensions`: optional dimension allowlist for linked-container exchange.
  - Example:
    ```json
    {
      "linked_container_exchange_mode": "cross_dimension",
      "linked_container_scan_limit": 64,
      "allowed_exchange_dimensions": [
        "minecraft:overworld",
        "minecraft:the_nether"
      ]
    }
    ```
    An empty `allowed_exchange_dimensions` list allows all dimensions for the selected mode.

### Changed

- `Count` sorting now shows the most abundant items first and falls back to item name for stable ordering.
- `Name` sorting is case-insensitive and falls back to count for stable ordering.
- Linked container network requests now include the source dimension instead of only block coordinates.

### Fixed

- Improved compatibility with Carpet/debug renderers so linked container outlines are less likely to be hidden or overwritten.
- Fixed overlap between the TakeItOut screen toolbar buttons and the world/container status text.

### Notes

- Litematica already counts items stored in shulker boxes in the player's inventory; TakeItOut only adds linked world-container counts on top.
- Linked container material counts and extraction use the configured server-side scan limit per request.
- Linked container outlines are still rendered only in the player's current dimension.
