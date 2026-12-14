import re
raw = open("investigation/dumpsys_samsungcam.txt", "rb").read()
txt = raw.decode("utf-16", errors="ignore") if raw[:2] in (b"\xff\xfe", b"\xfe\xff") or raw.count(b"\x00") > len(raw)//10 else raw.decode("utf-8", errors="ignore")
lines = txt.splitlines()
# find camera sections: lines containing 'Camera ID:' headings or '== Camera' etc
for i, l in enumerate(lines):
    if "cameraClientHint" in l or "availableSessionKeys" in l and "samsung.android.request" in l:
        print(i, l.strip())
        # next 3 lines may hold values
        for j in range(1, 4):
            if i+j < len(lines):
                print("   ", lines[i+j].strip()[:200])

print("\n=== sections headers ===")
for i, l in enumerate(lines):
    if re.search(r"(Camera device|Camera ID:|== .*camera|Device .*ID)", l, re.I) and len(l.strip()) < 160:
        print(i, l.strip())
