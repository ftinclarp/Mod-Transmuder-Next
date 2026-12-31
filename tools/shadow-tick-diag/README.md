# shadow-tick-diag — headless 1.7.10 shadow-server TICK proof (dry/logic test, no GUI automation)

TURN-38 dry/static proof: reproduce the runtimeOnly Unsafe-stub IntegratedServer creation OUTSIDE any
Minecraft client / X11, and prove the shadow server's run loop ticks (totalWorldTime > 0) when the
phantom FML boot reaches AVAILABLE. Mirrors PhantomBridge.headlessFmlBoot + MtnLogicBridge
buildMinecraftStub/createShadowServer exactly (reflection; the production classes are used verbatim —
no 1.7.10 layer edits).

Observed PASS (this repo, 2026-12-30):
  Loader state = AVAILABLE
  stub ok (theMinecraft set, FMLClientHandler.client set)
  Loading dimension 0/1/-1 (ShadowWorld)
  poll t=510ms ws0=WorldServer totalWorldTime=5 serverIsInRunLoop=true
  PASS: server ticked, totalWorldTime=5 after 510ms

Run (needs the repo's 1.7.10 mods dir + extracted payload; ALL temp artifacts go on HDD under
$MTN_TMP/mtn-agent in the project tree — never /tmp tmpfs):
  export MTN_TMP="${MTN_TMP:-/mnt/Storage/dev/projects/java/mtn/MTN-tmp}"
  mkdir -p "$MTN_TMP/mtn-agent/payload" "$MTN_TMP/mtn-agent/diag/out" "$MTN_TMP/mtn-agent/diag/game"
  # extract payload once
  unzip -oq run/mods/mtn-layer-1.7.10.jar 'mtn_payload/*' -d "$MTN_TMP/mtn-agent/payload"
  /usr/lib/jvm/java-21-openjdk/bin/javac -d "$MTN_TMP/mtn-agent/diag/out" tools/shadow-tick-diag/Diag.java
  /usr/lib/jvm/java-21-openjdk/bin/java -Djava.io.tmpdir="$MTN_TMP" \
      -Djava.library.path="$MTN_TMP/mtn-agent/payload/mtn_payload/1.7.10/natives" \
      -cp "$MTN_TMP/mtn-agent/diag/out" Diag "$MTN_TMP/mtn-agent/diag/game" \
      <repo>/run/mods "$MTN_TMP/mtn-agent/payload/mtn_payload/1.7.10" /nonexistent --fml
  # PASS = "PASS: server ticked"

## TURN-46: cross-chest isolation + downgrade-mechanism proof (Diag2.java)

Headless two-position probe against the REAL shadow server (vanilla chest, emerald marker):

1. `ISO: PASS - shadow TE storage is PER-POS` — placing a second chest at B does NOT clobber A
   (A te identity unchanged, A slot0 keeps `minecraft:emerald`, B fresh/null, A!=B distinct objects).
   Conclusive: there is NO shared/global/last shadow-TE across positions.

2. `MECH: OLD setBlock(0,3) ... slot0 emerald -> null (state lost = the downgrade mechanism)` then
   `MECH: GUARDED ... slot0 emerald (state preserved)` + `ISO: PASS - mechanism + guard proven` —
   1.7.10 `World.setBlock -> Chunk.func_150807_a` FULL-REPLACES a same-block chest when the new
   metadata differs, so the old open-path `setBlock(...,0,3)` re-created an upgraded gold chest as a
   default iron/54 TileEntity on every empty-hand open (the reported A->iron/54 downgrade). The
   guarded idempotent materialize (skip setBlock when the same block is already present) preserves it.

3. `OPEN: PASS - shadow open/close state balances (upgrade no longer blocked)` — the 1.7.10 chest TE's
   near-player counter is 0, becomes 1 after `openInventory()`, returns to 0 after `closeInventory()`.
   This is the TURN-49 root cause: `TileEntityIronChest.applyUpgradeItem` returns `null` while
   `numUsingPlayers > 0` (its bytecode: `getfield numUsingPlayers; ifle ...; else return null`) so
   `onItemUseFirst` returns false and the upgrade is rejected; an open/close left the count stuck at 1
   because the 1.21.1 GUI close never reached the shadow TE. The bridge now calls `closeInventory()` on
   every 1.21.1 container close AND clears any stale positive count before an upgrade.

Run: same as Diag (class `Diag2`).
