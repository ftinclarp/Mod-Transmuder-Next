# MTN-VISUAL-001 — 1.7.10 localization + textures/models bridged into 1.21.1

Brings visual fidelity to the proxy bridge: bridged 1.7.10 items/blocks get their **resolved
display names** (parsed `en_US.lang` + the 1.7.10 `StatCollector`/`getLocalizedName` hints) and the
host client gains a **generated runtime resource pack** with the mods' textures + 1.21.1 item/block
models + blockstates; TE-proxy blocks render as **real chests** (vanilla `ChestBlockEntityRenderer`
via `LidOpenable`, not plain/missing cubes). No mixins; no 1.7.10 class-declaration changes (runtime
ASM; host-side only). MTN-layer-1.7.10 untouched.

## What was added

- `example/phantom/MtnVisual.java` — lang parsing (`assets/<modid>/lang/en_US.lang` + `en_us.lang`),
  texture extraction + model/blockstate generation into `<configDir>/mtn/1.7.10/generated-resources`
  (idempotent `.mtn-generated` marker keyed by mod-set hash; lowercase pack paths — vanilla rejects
  uppercase), and the runtime resource pack registration (`ResourcePackProvider` reflection-inject
  into `ResourcePackManager.providers`, always-enabled `TOP` position, `reloadResources()` at
  `CLIENT_STARTED`).
- `PhantomBridge` — capture-time name/icon/container-title resolution; facts extended: block
  `[14]=name [15]=icon`, item `[7]=name [8]=icon`. Container titles keyed by TE id (`IronChest.IRON`
  -> "Iron Chest"), with a block-name fallback. Tier-metadata lang-key candidates for blocks
  (`tile.ironchest:IRON.name`).
- `MtnNamedItem` / `MtnNamedBlockItem` — `getName(ItemStack)` returns the resolved literal (also used
  by inventory/hotbar/creative/`/give`).
- `MtnProxyBlock` — `openContainer` title from `resolvedTitle(teSource)` (was the raw `"MTN TE ..."`).
- `MtnProxyBlockEntity` — `implements LidOpenable`, `getAnimationProgress(0f)`.
- `PhantomBridgeClient` — registers the vanilla chest BER for the proxy BlockEntityType +
  installs the pack at `CLIENT_STARTED`.
- `PhantomSelftest` — new `visual.*` checks (9) + MtnGuiChecks gained a world-view screenshot step
  and a bridged upgrade item in slot 1.

## Localization resolved (host lang parse as the authoritative source)

| bridged entry | captured unlocalized | lang key | resolved name |
|---|---|---|---|
| ironchest:blockironchest | `tile.IronChest` | `tile.ironchest:IRON.name` (tier hint) | **Iron Chest** |
| container (TE `IronChest.IRON`) | `getInventoryName()` | block-name fallback | **Iron Chest** |
| ironchest:irongoldupgrade | `item.ironchest:IRONGOLD` | `item.ironchest:IRONGOLD.name` | **Iron to Gold Chest Upgrade** |
| mtnexample:myitem | `item.myitem` | `item.myitem.name` | **My Item** |
| mtnexample:myblock | `tile.myblock` | `tile.myblock.name` | **My Block** |
| mtnexample:mychest_block | `tile.mychest_block` | `tile.mychest_block.name` | **My Chest** |

Lang files parsed: 2 (ironchest + mtnexample), 26 keys. `breakLang` makes every resolution return
`<break-lang><raw>` — RED proof.

## Generated runtime pack

- Path: `<configDir> / mtn / 1.7.10 / generated-resources` (386 KB, idempotent marker, regenerated
  on mod-set change; recreated after a layer-jar re-extract).
- Item models (13): `ironchest` blockironchest + 9 upgrades
  (irongoldupgrade, golddiamondupgrade, coppersilverupgrade, silvergoldupgrade, woodironupgrade,
  woodcopperupgrade, copperironupgrade, diamondcrystalupgrade, diamondobsidianupgrade),
  `mtnexample` myitem, myblock, mychest_block. IronChest upgrades use a camelCase-to-lowercase
  texture match (e.g. `ironGoldUpgrade.png` -> `textures/item/irongoldupgrade.png`).
- Block models + blockstates (3): ironchest/blockironchest (tier chest texture), mtnexample/myblock
  (cube_all), mtnexample/mychest_block (tier/cube). TE-proxy blocks render in-world via the chest BER.
- Textures extracted: 50 (items/blocks/model dirs; 1.7.10 `items`/`blocks` re-homed to 1.21.1
  `item`/`block`; filenames lowercased).
- Registered automatically as an always-enabled client pack (`mtn_generated`, `TOP`, fixed) — no
  manual enabling; verified by `mc.getResourcePackManager().hasProfile(...)` and
  `getResource(ironchest:textures/item/irongoldupgrade.png)`.

## Verification matrix (2026-12-24, Xvfb `:99` only, one client at a time)

| run | result |
|---|---|
| selftest plain `-Dphantom.runtimeOnly=true -Dphantom.selftest=true` | **61 checks, 0 FAILURES** (exit 0) |
| RED A `... -Dphantom.breakLang=true` | **4 FAILURES** (lang_item_name, lang_block_item_name, lang_upgrade_name, lang_container_title) -> exit 1 |
| RED B `... -Dphantom.breakAssets=true` | **3 FAILURES** (assets_models_generated, texture_resolves, models_resolve) -> exit 1 |
| windowed 1.7.10 `world=12345 worldDriven showWindow gui1710 idle_secs=40` | **gui1710: PASS** (GuiChest on real 54-slot IronChest TE, transfer round-trip, close) -> exit 0 |
| default-mode smoke `-Dphantom.smoke=true` | **8 checks, 0 FAILURES** (exit 0) |
| launcher parity `FABRIC_API=1 scripts/launcher-parity-smoke.sh` | **captured=13 registered=13 failed=0 title=1** -> GREEN (exit 0) |

Regression checks kept green: `te.*` import/roundtrip/container (breakTeOpen), `gui1211.*` GUI phase
(9 checks incl. the new `place_and_stage` + world-view screenshot), smoke 8/8, parity 13/13.

## Screenshots (reports/)

- `GUI-1211-open.png` — 1.21.1 `GenericContainerScreen` for the proxy Iron Chest: title **Iron
  Chest**, slot 0 = 5 iron ingots, slot 1 = the bridged `irongoldupgrade` item (generated model
  texture). 
- `GUI-1211-reopen.png` — re-rendered after close/reopen (persistence).
- `VISUAL-1211-chest-world.png` — in-world view of the placed TE-proxy block rendered as a **real
  chest** by the vanilla `ChestBlockEntityRenderer` (not a flat/missing cube).
- `GUI-both-windows.png` — Xvfb root grab with the 1.21.1 host window and the 1.7.10 GuiChest window.
- `GUI-1710-chest.png` — 1.7.10 framebuffer GuiChest on the real IronChest TE.

## Commits

- `Mod-Transmuder-Next@<hash>` (MTN-VISUAL-001) — pushed.
- `MTN-layer-1.7.10` untouched (clean). `MTN-dist` is a plain folder (not git); `mods/` jar refreshed.

## Gaps (see MIGRATION-ISSUES.md)

Custom tiered-chest textures/models (custom BER binding the tier sprite; the vanilla chest
renderer binds `minecraft:entity/chest/normal` for every proxy), custom 1.7.10 GUIs/`GuiInventory`,
vanilla container-title keys not present in any lang file (resolved via the block-name fallback),
and 1.7.10 non-lowercase texture paths (normalized to lowercase in the generated pack).
