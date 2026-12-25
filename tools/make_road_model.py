"""Builds app/src/main/assets/road.glb: the road under the 3D car.

In metres, +Z is ahead, Y up, the car's lane centred on X = 0.
Nodes the app uses: "Dashes" (scrolled backwards with the car's speed), "Road" and "Shadow" (still).
Run:  python3 tools/make_road_model.py
"""
import json
import struct
from pathlib import Path

import numpy as np

OUT = Path(__file__).resolve().parent.parent / "app/src/main/assets/road.glb"
LANE = 3.5          # lane width
DASH, PERIOD = 3.0, 9.0
FAR = 34.0          # how far ahead and behind the road reaches


def fade(z):
    """1 near the car, fading to 0 at the far ends."""
    return float(np.clip(1 - (abs(z) - 9) / (FAR - 9), 0, 1))


def quad_strip(x0, x1, zs, y, rgb, alpha):
    """Flat strip from x0 to x1 along the z values, colour faded with distance."""
    pos, col, idx = [], [], []
    for z in zs:
        a = alpha * fade(z)
        pos += [(x0, y, z), (x1, y, z)]
        col += [rgb + [a], rgb + [a]]
    for i in range(len(zs) - 1):
        k = 2 * i
        idx += [k, k + 2, k + 1, k + 1, k + 2, k + 3]
    return pos, col, idx


def merge(parts):
    P, C, I, base = [], [], [], 0
    for p, c, i in parts:
        P += p; C += c; I += [x + base for x in i]; base += len(p)
    return np.array(P, np.float32), np.array(C, np.float32), np.array(I, np.uint32)


zs = list(np.linspace(-FAR, FAR, 35))
road = merge([quad_strip(-1.5 * LANE, 1.5 * LANE, zs, 0.0, [0.35, 0.37, 0.40], 0.30)])
edges = merge([
    quad_strip(-1.5 * LANE - 0.15, -1.5 * LANE, zs, 0.004, [0.95, 0.95, 0.95], 0.85),
    quad_strip(1.5 * LANE, 1.5 * LANE + 0.15, zs, 0.004, [0.95, 0.95, 0.95], 0.85),
])
dash_parts = []
for x in (-LANE / 2, LANE / 2):
    z = -FAR - PERIOD
    while z < FAR:
        dash_parts.append(quad_strip(x - 0.07, x + 0.07, [z, z + DASH], 0.006, [0.98, 0.98, 0.98], 0.95))
        z += PERIOD
dashes = merge(dash_parts)

# Soft shadow under the car (an ellipse that fades out)
seg, rings = 40, 6
sp, sc, si = [(0.0, 0.003, 0.0)], [[0, 0, 0, 0.55]], []
for r in range(1, rings + 1):
    t = r / rings
    for k in range(seg):
        a = 2 * np.pi * k / seg
        sp.append((1.25 * t * np.cos(a), 0.003, 2.75 * t * np.sin(a)))
        sc.append([0, 0, 0, 0.55 * (1 - t) ** 1.5])
for k in range(seg):
    si += [0, 1 + (k + 1) % seg, 1 + k]
for r in range(1, rings):
    a0, b0 = 1 + (r - 1) * seg, 1 + r * seg
    for k in range(seg):
        k1 = (k + 1) % seg
        si += [a0 + k, a0 + k1, b0 + k, b0 + k, a0 + k1, b0 + k1]
shadow = (np.array(sp, np.float32), np.array(sc, np.float32), np.array(si, np.uint32))

MESHES = [("Road", road, 0), ("Edges", edges, 1), ("Dashes", dashes, 1), ("Shadow", shadow, 2)]
MATERIALS = [
    {"name": "RoadSurface", "alphaMode": "BLEND", "doubleSided": True,
     "pbrMetallicRoughness": {"baseColorFactor": [1, 1, 1, 1], "metallicFactor": 0, "roughnessFactor": 1}},
    {"name": "RoadPaint", "alphaMode": "BLEND", "doubleSided": True, "emissiveFactor": [0.35, 0.35, 0.35],
     "pbrMetallicRoughness": {"baseColorFactor": [1, 1, 1, 1], "metallicFactor": 0, "roughnessFactor": 0.8}},
    {"name": "CarShadow", "alphaMode": "BLEND", "doubleSided": True,
     "extensions": {"KHR_materials_unlit": {}},
     "pbrMetallicRoughness": {"baseColorFactor": [1, 1, 1, 1], "metallicFactor": 0, "roughnessFactor": 1}},
]

bins, views, accs, meshes, nodes = [], [], [], [], []
off = 0


def push(arr, target):
    global off
    b = arr.tobytes(); pad = (-len(b)) % 4
    bins.append(b + b"\0" * pad)
    views.append({"buffer": 0, "byteOffset": off, "byteLength": len(b), "target": target})
    off += len(b) + pad
    return len(views) - 1


for name, (P, C, I), mat in MESHES:
    N = np.tile(np.array([[0, 1, 0]], np.float32), (len(P), 1))
    accs.append({"bufferView": push(P, 34962), "componentType": 5126, "count": len(P), "type": "VEC3",
                 "min": P.min(0).tolist(), "max": P.max(0).tolist()})
    pa = len(accs) - 1
    accs.append({"bufferView": push(N, 34962), "componentType": 5126, "count": len(N), "type": "VEC3"}); na = len(accs) - 1
    accs.append({"bufferView": push(C, 34962), "componentType": 5126, "count": len(C), "type": "VEC4"}); ca = len(accs) - 1
    accs.append({"bufferView": push(I, 34963), "componentType": 5125, "count": len(I), "type": "SCALAR"}); ia = len(accs) - 1
    meshes.append({"name": name, "primitives": [{"attributes": {"POSITION": pa, "NORMAL": na, "COLOR_0": ca}, "indices": ia, "material": mat}]})
    nodes.append({"name": name, "mesh": len(meshes) - 1})

gltf = {"asset": {"version": "2.0", "generator": "make_road_model.py"}, "extensionsUsed": ["KHR_materials_unlit"],
        "scene": 0, "scenes": [{"nodes": list(range(len(nodes)))}], "nodes": nodes, "meshes": meshes,
        "materials": MATERIALS, "accessors": accs, "bufferViews": views, "buffers": [{"byteLength": off}]}
js = json.dumps(gltf, separators=(",", ":")).encode(); js += b" " * ((-len(js)) % 4)
bb = b"".join(bins)
OUT.write_bytes(struct.pack("<III", 0x46546C67, 2, 28 + len(js) + len(bb)) + struct.pack("<II", len(js), 0x4E4F534A) + js
                + struct.pack("<II", len(bb), 0x004E4942) + bb)
print("wrote", OUT, OUT.stat().st_size // 1024, "KB")
