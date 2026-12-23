MTN-TESTGAP-001 — proxy-bridge test matrix: evidence
=====================================================

Date: 2026-12-23.  Jar sha256 start: 8d0a76c27d4c946e (Mod-Transmuder-Next).

The bug being closed
--------------------
Without fabric-api the 1.21.1 client freezes the BuiltInRegistries inside vanilla
`Bootstrap.initialize()` (nothing defers the freeze). The host bridge then registered proxies
post-freeze and every one threw `IllegalStateException: This registry can't create intrusive
holders`, previously swallowed as a WARN: 13 captured / 0 registered / 13 swallowed.

Two-mode matrix (all on the final jar)
--------------------------------------
A  runtimeOnly selftest            fabric-api          -> 28 checks, 0 FAILURES, PASS
B  default-client smoke            fabric-api          -> 5 checks, 0 FAILURES, GREEN
                                                 (reg-before-freeze holds; tabs populated)
B' default-client smoke, no fabric fabric-api excluded  -> 5 checks, 0 FAILURES, GREEN
   (`-PnoFabricApi`, defrost fallback)        (loud fallback, no crash, verify OK)
B''B' with fallback disabled              -> 5 checks, 4 FAILURES, RED (the regression)
   (`-Dphantom.noDefrostFallback=true`)        captured=13 registered=0 failed=13
Parity cell B (KnotClient, dist)   fabric-api          -> captured=13 registered=13 failed=0 GREEN
Parity cell A (KnotClient, dist)   no fabric-api       -> captured=13 registered=13 failed=0 GREEN
                                                 + degraded creative-tab warning; post-refreeze
                                                 get/getKey/getEntry round-trip + iterate OK

Commands
--------
    ./gradlew runClient -Dphantom.selftest=true -Dphantom.runtimeOnly=true          # A
    ./gradlew runClient -Dphantom.smoke=true                                        # B
    ./gradlew runClient -PnoFabricApi -Dphantom.smoke=true                          # B'
    ./gradlew runClient -PnoFabricApi -Dphantom.smoke=true -Dphantom.noDefrostFallback=true  # B''
    FABRIC_API=1 scripts/launcher-parity-smoke.sh                                   # parity B
    FABRIC_API=0 scripts/launcher-parity-smoke.sh                                   # parity A

Design
------
fabric-api is the STANDARD dependency (creative tabs via ItemGroupEvents, tags/recipes interop,
registry-sync deferral). Without it, frozen-registry registration is handled by a LOUD localized
defrost/refreeze fallback (reflect `SimpleRegistry.frozen` + `intrusiveValueToEntry`, yarn +
intermediary `field_36463`/`field_40584` names) so the degradation cell boots without the
intrusive-holders crash; archives in `reports/` keep the raw logs below (none kept on disk).
