"""Compares rendered screens with the previous run's and prints a Markdown summary.

Usage: compare_screens.py <previous dir> <current dir> <diff dir>
Writes an image per changed screen to <diff dir>: the changed pixels in red over a faded copy.
"""
import sys
from pathlib import Path

from PIL import Image, ImageChops

previous, current, diff_dir = (Path(a) for a in sys.argv[1:4])
diff_dir.mkdir(parents=True, exist_ok=True)

rows = []
for shot in sorted(current.glob("*.png")):
    old = previous / shot.name
    if not old.exists():
        rows.append((shot.name, "new", ""))
        continue
    a = Image.open(old).convert("RGB")
    b = Image.open(shot).convert("RGB")
    if a.size != b.size:
        rows.append((shot.name, "size changed", f"{a.size} → {b.size}"))
        continue
    mask = ImageChops.difference(a, b).convert("L").point(lambda v: 255 if v > 24 else 0)
    changed = sum(1 for v in mask.getdata() if v)
    share = changed / (b.size[0] * b.size[1])
    if changed == 0:
        rows.append((shot.name, "same", ""))
        continue
    faded = Image.blend(b, Image.new("RGB", b.size, "white"), 0.6)
    faded.paste(Image.new("RGB", b.size, (220, 0, 0)), mask=mask)
    faded.save(diff_dir / shot.name)
    rows.append((shot.name, "changed", f"{share:.1%} of pixels"))

for gone in sorted(p.name for p in previous.glob("*.png") if not (current / p.name).exists()):
    rows.append((gone, "removed", ""))

print("## Screens\n")
if not rows:
    print("No screens rendered.")
else:
    print("| Screen | Result | Detail |")
    print("|---|---|---|")
    for name, result, detail in rows:
        print(f"| {name} | {result} | {detail} |")
    if any(r[1] == "changed" for r in rows):
        print("\nChanged pixels are red in the `screenshot-diffs` artifact.")
