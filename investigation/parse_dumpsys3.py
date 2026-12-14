raw = open("investigation/dumpsys_samsungcam.txt", "rb").read()
txt = raw.decode("utf-16", errors="ignore") if raw[:2] in (b"\xff\xfe", b"\xfe\xff") else raw.decode("utf-8", errors="ignore")
lines = txt.splitlines()
needles = ["8000000e","80000049","80000043","8000004f","8000006f","80020000","8000003f","80000040"]
for i,l in enumerate(lines):
    for n in needles:
        if n.lower() in l.lower():
            print(i, l.strip()[:220])
            break
print("\n--- legacy20 dumpState tail headers ---")
for i in range(3698, 5017):
    l=lines[i].strip()
    if l and (l[0].isalpha() or l.startswith("==")) and len(l)<140:
        # print section-like lines only occasionally: those with : and no fd/addr
        if "fd[" not in l and "addr=" not in l:
            print(i, l[:180])
