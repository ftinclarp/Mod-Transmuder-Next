# Mod-Transmuder-Next

## Current project status (PARITY / MTN-TE-BRIDGE-001 / MTN-GUI-001 / MTN-VISUAL-001)

This repo is the Fabric 1.21.1 **host** side of the MTN phantom bridge: it boots a relocated
1.7.10 + Forge runtime in-process, captures the loaded 1.7.10 mods' registries, and auto-bridges
every block/item into 1.21.1 (one proxy per 1.7.10 registry entry). MTN-TE-BRIDGE-001 adds the
first **tile-entity → container bridge**: 1.7.10 blocks with a `TileEntity` become an
`MtnProxyBlock` / `phantom:te_proxy` BlockEntity whose inventory persists in the 1.21.1 chunk,
with NBT/ItemStack conversion in both directions (`MtnNbtBridge`) and a vanilla
`GenericContainerScreenHandler` opened on right-click. MTN-GUI-001 proves the bridge renders a
**real container GUI on both runtimes** under Xvfb (never `:0`): the 1.21.1 client renders the
packet-opened `GenericContainerScreen` (52-check selftest, 8 new `gui1211.*` checks + screenshots),
and the windowed 1.7.10 client renders a `GuiChest` backed by the real IronChest TileEntity with a
slot transfer round-trip (+ screenshots). See `reports/MTN-GUI-001-VERIFY.md`.

MTN-VISUAL-001 adds **visual fidelity to the bridge**: bridged 1.7.10 items/blocks/containers get
their **resolved display names** (parsed `en_US.lang` + `StatCollector`/`getLocalizedName` hints,
with tier-metadata-key candidates like `tile.ironchest:IRON.name` → "Iron Chest") instead of raw
ids, and the host generates an auto-enabled **runtime resource pack**
(`<configDir>/mtn/1.7.10/generated-resources`, lowercase paths, idempotent marker) with the runtime
mods' textures + 1.21.1 item/block models + blockstates; TE-proxy blocks render as **real chests**
(vanilla `ChestBlockEntityRenderer` via `LidOpenable`). Selftest 61/61, smoke 8/8, fallback-free;
RED proofs `-Dphantom.breakLang` / `-Dphantom.breakAssets`. See
`reports/MTN-VISUAL-001-VERIFY.md`.

- **fabric-api 0.102.0+1.21.1 is a REQUIRED dependency** (creative tabs via ItemGroupEvents,
  interop/tags, registry-sync freezing). The primary parity cell is the with-fabric-api run.
- Running **without** fabric-api is only a degradation smoke (must not crash, must log a clear
  "fabric-api required / creative tab not populated" warning); it is **not** a 13/13 parity target
  and is unsupported for parity.
- See `RUNNING_SETUP.md` (build/run, 61-check selftest, TE-bridge + GUI + VISUAL flags),
  `docs/ARCHITECTURE.md`, and `reports/MTN-TE-BRIDGE-001-VERIFY.md` / `reports/TE-NOTES.md` /
  `reports/MTN-GUI-001-VERIFY.md` / `reports/MTN-VISUAL-001-VERIFY.md` for the full matrix and
  RED/GREEN proofs.

The `--dry-run --config transmuder.json` CLI skeleton below is the legacy first-stage scaffold and
is not the operative path.

## Build & Run (skeleton)

Step 1 of 5 — compilable skeleton only. No pipeline stages exist yet:
`--dry-run` validates the config and prints the planned stage order,
everything else reports "not implemented yet".

Requirements: JDK 21 (Gradle toolchain), internet access on first run
(downloads the Gradle distribution and dependencies).

```sh
# Compile and run the tests
./gradlew build

# Show the full CLI surface (help)
./gradlew run --args="--help"

# Dry-run against a valid config (prints planned stages, exits 0)
./gradlew run --args="--dry-run --config transmuder.json"
```

A minimal config file `transmuder.json` looks like:

```json
{
  "template_zip_url": "https://example.com/fabric-example-mod.zip",
  "transmudation_output": "out",
  "transmudation_input": "in-mods",
  "rewrite_data": [],
  "stop_if_fail": true
}
```

`config.example.json` is the template with placeholder values — copy it to
`config.json`, adjust the paths, and run. `config.json` is gitignored
(local-only); only `config.example.json` is tracked.

```sh
# First-time setup
cp config.example.json config.json   # then edit transmudation_input

# Run the pipeline
./gradlew run --args="--config config.json"
```

Invalid config (missing keys, unknown keys, wrong types) → exit 2 with an
`ERROR:` line on stderr. See `docs/ARCHITECTURE.md` §6–§7 for the full CLI
and exit-code contract.

## License

MIT. See [LICENSE](LICENSE).

