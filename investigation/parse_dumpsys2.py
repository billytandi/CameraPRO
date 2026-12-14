import re
raw = open("investigation/dumpsys_samsungcam.txt", "rb").read()
txt = raw.decode("utf-16", errors="ignore") if raw[:2] in (b"\xff\xfe", b"\xfe\xff") else raw.decode("utf-8", errors="ignore")
lines = txt.splitlines()

# tag map from the trailing dictionary: 0x........ (name) with type N
tagmap = {}
for l in lines:
    m = re.match(r"\s*(0x[0-9a-fA-F]+)\s+\(([^)]+)\)\s+with type (\d+)", l)
    if m:
        tagmap[int(m.group(1), 16)] = (m.group(2), int(m.group(3)))
print(f"tagmap entries: {len(tagmap)}")
for tid in sorted(tagmap):
    name, typ = tagmap[tid]
    if any(k in name for k in ["shootingMode","cameraClient","opticalStabilization","recordingMaxFps","recordingMinFps","swSuper","swVideo","operationMode","availableSessionKeys","sensorMode"]):
        print(f"0x{tid:08x} {name} type={typ}")

def u32(v):
    return v & 0xFFFFFFFF

print("\n=== availableSessionKeys per HAL device ===")
cur = "?"
for i, l in enumerate(lines):
    m = re.search(r"Camera HAL device device@3\.5/legacy/(\d+) \(.*static information", l)
    if m:
        cur = m.group(1)
    if "samsung.android.request.availableSessionKeys" in l:
        vals = []
        j = i + 1
        while j < len(lines) and len(vals) < 40:
            ls = lines[j].strip()
            if ls.startswith("["):
                vals += [int(x) for x in re.findall(r"-?\d+", ls)]
            elif vals:
                break
            j += 1
        decoded = []
        for v in vals:
            uv = u32(v)
            nm = tagmap.get(uv, ("?", -1))[0]
            decoded.append(f"0x{uv:08x}({nm})")
        print(f"device legacy/{cur} count={len(vals)}: " + ", ".join(decoded))

print("\n=== legacy/20 dumpState (active session) interesting lines ===")
for i in range(3698, min(5017, len(lines))):
    l = lines[i]
    if any(k in l for k in ["shootingMode","cameraClient","opticalStabil","recordingM","swSuper","swVideo","operationMode","sessionParam","SessionParam","settings","Settings"]):
        print(i, l.strip()[:250])
