#!/usr/bin/env python3
"""TESTS-REAL-001 PART A — merge the phantom 1.7.10 runtime classes into ONE classfile dir in
runtime resolution order, so the JaCoCo report sees byte-identical inputs (0 'does not match').

The phantom loader (PhantomLaunchLoader.findClass) resolves each mtn.minecraft_layer.* /
mtn.forge_layer.* class from, in order (first match wins over the URL list, URLClassLoader):
  1. ../MTN-layer-1.7.10/build/libs/mtn-layer-1.7.10.jar  (single-jar payload: Forge 1.7.10 +
     launchwrapper + vanilla classes, first-wins-merged)
  2. ../MTN-layer-1.7.10/payload/mods/*.jar relocated copies (relocation moves them out of
     mtn.* -> skipped here)
  3. (removed — MTN-LAYER-PACK-001: payload/classes was fully redundant with the forge-phantom jar
     except Start.class; the two vendored jars above cover vanilla + forge/FML + launchwrapper)
  * object override: mtn/forge_layer/cpw/mods/fml/common/registry/ObjectHolderRef served VERBATIM
    from ../MTN-transformer-1.7.10/build/libs/mtn-transformer-1.7.10.jar!__phantom_override/...
    (FORGE-005, JDK21-safe shim)
then the T-6.B nopSystemExit transform runs on every mtn/* class (see ApplyNopExit.java).

Usage: merge_mtn.py <outdir> [--all] ; exits 0. Prints the class-count per source.
"""
import os, sys, zipfile, shutil

def want(entry):
    if not entry.endswith(".class"):
        return False
    return entry.startswith("mtn/minecraft_layer/") or entry.startswith("mtn/forge_layer/")

def main():
    repo = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
    mtn_root = os.path.dirname(repo)
    layer = os.path.join(mtn_root, "MTN-layer-1.7.10", "vendored")
    transformer = os.path.join(mtn_root, "MTN-transformer-1.7.10", "build/libs/mtn-transformer-1.7.10.jar")
    outdir = os.path.abspath(sys.argv[1] if len(sys.argv) > 1 else os.path.join(repo, "tools/jacoco/classfiles"))
    if os.path.isdir(outdir):
        shutil.rmtree(outdir)
    os.makedirs(outdir, exist_ok=True)

    sources = [
        ("jar", os.path.join(layer, "forge-phantom-1.7.10.jar")),
        ("jar", os.path.join(layer, "launchwrapper-1.12-phantom.jar")),
    ]
    override_jar = transformer
    override_entry = "__phantom_override/mtn/forge_layer/cpw/mods/fml/common/registry/ObjectHolderRef.class"

    written = 0
    skipped = 0
    for kind, path in sources:
        n = 0
        if kind == "jar":
            with zipfile.ZipFile(path) as z:
                for entry in z.namelist():
                    if not want(entry):
                        continue
                    dst = os.path.join(outdir, entry)
                    if os.path.exists(dst):
                        skipped += 1
                        continue
                    os.makedirs(os.path.dirname(dst), exist_ok=True)
                    with z.open(entry) as src, open(dst, "wb") as f:
                        shutil.copyfileobj(src, f)
                    n += 1
        else:  # dir — walk files, relative path = entry path
            for root, _, files in os.walk(path):
                for fn in files:
                    if not fn.endswith(".class"):
                        continue
                    rel = os.path.relpath(os.path.join(root, fn), path)
                    if not want(rel):
                        continue
                    dst = os.path.join(outdir, rel)
                    if os.path.exists(dst):
                        skipped += 1
                        continue
                    os.makedirs(os.path.dirname(dst), exist_ok=True)
                    shutil.copyfile(os.path.join(root, fn), dst)
                    n += 1
        written += n
        print(f"merge: {os.path.basename(path):<40} added={n}")

    # FORGE-005 ObjectHolderRef override: force-write (replaces the forge-jar original)
    ovr_dst = os.path.join(outdir, "mtn/forge_layer/cpw/mods/fml/common/registry/ObjectHolderRef.class")
    with zipfile.ZipFile(override_jar) as z:
        os.makedirs(os.path.dirname(ovr_dst), exist_ok=True)
        with z.open(override_entry) as src, open(ovr_dst, "wb") as f:
            shutil.copyfileobj(src, f)
    print(f"merge: ObjectHolderRef override  overwritten=1")
    print(f"merge: total mtn classes in {outdir} = {written + 1} (skipped {skipped})")

if __name__ == "__main__":
    main()
