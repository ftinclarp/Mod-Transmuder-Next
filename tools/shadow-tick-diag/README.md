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

## TURN-50: real CurseForge SRG jar (canonical fixture) + SRG->MCP remap proof

The canonical IronChest is now the REAL reobf (SRG) CurseForge jar
`ironchest-1.7.10-6.0.62.742-universal.jar` (sha256 a300fcf2..., SRG member names; the old dev/MCP jar is
kept ONLY as `MTN-dev-fixtures/ironchest-1.7.10.devMCP-fixture.jar`, outside any mods/ dir). MTN's shadow
layer is MCP-named, so a reobf mod's field_*/func_* references must be remapped at load time.

`DiagSrg <srg-jar> <mcpCsv-or-> <layer-jar>` — dry proof of the SRG->MCP remap on the byte-identical real
jar through the ACTUAL Relocator code path. TURN-51: an SRG member whose mcp908/stable_12 names disagree is
resolved by VALIDATING each candidate name+descriptor against the LAYER's declared members (e.g.
field_72995_K is isClient in mcp908 but isRemote in the layer — the layer wins, generically):
    /usr/lib/jvm/java-21-openjdk/bin/java -cp <transformer.jar>:<DiagSrg-dir> DiagSrg \
        ironchest-1.7.10-6.0.62.742-universal.jar /mnt/Storage/dev/projects/java/mtn/MTN-1.7.10-mcp/mcp/conf \
        <repo>/run/mods/mtn-layer-1.7.10.jar
    # expect: INVOKED members: pass=134 srg-preserved=4 FAIL=0 ; declaration-only unbound overrides=1
    #         field_72995_K (World) -> isRemote ; RESULT: PASS
    # (the 4 srg-preserved are client-render fields the LAYER declares under the same SRG names ->
    #  resolvable; the 1 unbound-decl func_145818_k_ is a declaration-only override variant never invoked)

Real staging + FML discovery on the SRG jar (mirrors prod): add `--stagemods --regs` to a Diag2 run:
    java -cp <...>/out2 Diag2 <gamedir> <repo>/run/mods <payload> <modsDir-with-only-SRG-jar> \
        <payload> --fml --mods --stagemods --regs
    # expect: Loader state = AVAILABLE ; REGISTRY itemRegistry=325 blockRegistry=172
    #   ironchest-items=[IronChest:BlockIronChest, 10 upgrade items] ; NO NoSuchField/NoSuchMethodError

Merge-count facts (SRG-keyed, side-0 preference; fields/methods):
mcp908 unique-keys 3997/3889 ; mcp_stable_12 unique 4791/4819 ; union 4946/4949 (>= max). 65 field + 88
method keys where the two tables name the same SRG member differently are EXPANDED as multiple candidates
in the bundled /srgmcp union; the Relocator picks the candidate the LAYER declares. Zero static precedence.

TURN-51 note: staging (remapJar) now performs NAMESPACE RELOCATION ONLY (SRG members stay SRG); the
per-class load-time Relocator — which can consult the loaded layer — does the SRG->MCP remap. The
`[phantom-relocate]` load logs therefore show the REAL field/method remap counts.

Run: same as Diag (class `Diag2`).
