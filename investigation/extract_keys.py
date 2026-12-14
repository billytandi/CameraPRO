import re, zipfile, sys, collections

apk = sys.argv[1] if len(sys.argv) > 1 else "investigation/SamsungCamera.apk"
keywords = [
    "samsung.android.control",
    "shootingMode",
    "cameraClient",
    "opticalStabilization",
    "recordingMaxFps",
    "recordingMinFps",
    "swSuperVideoStabilization",
    "swVideoStabilization",
    "superSteady",
    "SuperSteady",
]
found = collections.defaultdict(set)
with zipfile.ZipFile(apk) as z:
    print("ENTRIES:", [n for n in z.namelist() if n.endswith(".dex") or n.endswith(".so")][:40])
    for name in z.namelist():
        if not (name.endswith(".dex") or name.endswith(".so") or name.endswith(".arsc")):
            continue
        data = z.read(name)
        for m in re.finditer(rb"[ -~]{5,}", data):
            s = m.group().decode("ascii", "ignore")
            for kw in keywords:
                if kw.lower() in s.lower():
                    # keep plausible key-like strings shortish
                    if len(s) < 220:
                        found[kw].add(s)
for kw in keywords:
    print(f"\n=== {kw} ({len(found[kw])}) ===")
    for s in sorted(found[kw]):
        print(s)
