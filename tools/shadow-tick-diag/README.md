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

Run (needs the repo's 1.7.10 mods dir + extracted payload):
  # extract payload once
  unzip -oq run/mods/mtn-layer-1.7.10.jar 'mtn_payload/*' -d /tmp/mtn-payload
  mkdir -p /tmp/mtn-diag/out
  /usr/lib/jvm/java-21-openjdk/bin/javac -d /tmp/mtn-diag/out tools/shadow-tick-diag/Diag.java
  /usr/lib/jvm/java-21-openjdk/bin/java -Djava.library.path=/tmp/mtn-payload/mtn_payload/1.7.10/natives \
      -cp /tmp/mtn-diag/out Diag /tmp/gh <repo>/run/mods /tmp/mtn-payload/mtn_payload/1.7.10 /nonexistent --fml
  # PASS = "PASS: server ticked"
