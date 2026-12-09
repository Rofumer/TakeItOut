## 1.2.2

### Fixed

- **Litematica-Printer-Hana (RC10+) auto-takeout.** Restored automatic item extraction from shulker boxes in the inventory and linked world containers while printing with Litematica-Printer-Hana.
  - Hana's `TakeItOutAdapter` only observes `TakeitoutClient.awaitingStack` without sending extraction requests itself; TakeItOut now initiates the extraction directly when Hana requests a missing material with Auto Take Out enabled.
  - Works across all Hana printer modules (print, fluid removal, fill, cover, bedrock) without affecting BiliXWhite printer support.

### Requirements

- Minecraft 26.3
