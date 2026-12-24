"""Builds app/src/main/assets/car.glb: an original, low-poly large 4x4 SUV for the dashboard.

It is a generic SUV shape (not a copy of any maker's design). Units are metres.
Axes follow glTF: +Y up, +Z is the front of the car, +X is the car's left side.
Material names matter: the app recolours the one called "Body".

Run:  python3 tools/make_car_model.py
"""
import json
import math
import struct
import sys
from pathlib import Path

import numpy as np

OUT = Path(__file__).resolve().parent.parent / "app/src/main/assets/car.glb"

MATERIALS = {
    #  name        base colour (linear RGB)       metallic roughness  emissive
    "Body":      ([0.85, 0.86, 0.87], 0.35, 0.35, None),
    "Glass":     ([0.02, 0.025, 0.03], 0.0, 0.08, None),
    "Trim":      ([0.03, 0.03, 0.035], 0.0, 0.6, None),
    "Tyre":      ([0.015, 0.015, 0.015], 0.0, 0.9, None),
    "Rim":       ([0.6, 0.62, 0.64], 0.9, 0.3, None),
    "Chrome":    ([0.8, 0.8, 0.82], 1.0, 0.15, None),
    "HeadLight": ([0.9, 0.92, 0.95], 0.0, 0.1, [0.6, 0.65, 0.7]),
    "TailLight": ([0.5, 0.02, 0.02], 0.0, 0.2, [0.35, 0.0, 0.0]),
    "Amber":     ([0.9, 0.45, 0.02], 0.0, 0.2, [0.3, 0.12, 0.0]),
}

parts = {name: [] for name in MATERIALS}  # material -> list of (positions, normals, indices)


def add(mat, pos, nrm, idx):
    parts[mat].append((np.asarray(pos, np.float32), np.asarray(nrm, np.float32), np.asarray(idx, np.uint32)))


def rounded_rect(hw, bottom, top, r_top, r_bot, n=6):
    """Closed outline of a cross-section, counter-clockwise seen from the front (+Z)."""
    pts = []
    def arc(cx, cy, r, a0, a1):
        for k in range(n + 1):
            a = a0 + (a1 - a0) * k / n
            pts.append((cx + r * math.cos(a), cy + r * math.sin(a)))
    arc(-hw + r_bot, bottom + r_bot, r_bot, math.pi, 1.5 * math.pi)    # bottom right (x<0 is car's right)
    arc(hw - r_bot, bottom + r_bot, r_bot, 1.5 * math.pi, 2 * math.pi)  # bottom left
    arc(hw - r_top, top - r_top, r_top, 0, 0.5 * math.pi)                 # top left
    arc(-hw + r_top, top - r_top, r_top, 0.5 * math.pi, math.pi)          # top right
    return pts


def loft(mat, stations, n=6):
    """Joins cross-sections along Z. stations: (z, halfwidth, bottom, top, r_top, r_bot)."""
    rings = []
    for z, hw, b, t, rt, rb in stations:
        rings.append([(x, y, z) for x, y in rounded_rect(hw, b, t, rt, rb, n)])
    rings = np.array(rings, np.float64)  # S x P x 3
    S, P, _ = rings.shape
    pos = rings.reshape(-1, 3)
    idx = []
    for s in range(S - 1):
        for p in range(P):
            a = s * P + p
            b = s * P + (p + 1) % P
            c = (s + 1) * P + p
            d = (s + 1) * P + (p + 1) % P
            idx += [a, c, b, b, c, d]
    idx = np.array(idx).reshape(-1, 3)
    # Smooth normals around the sides
    nrm = np.zeros_like(pos)
    tri = pos[idx]
    fn = np.cross(tri[:, 1] - tri[:, 0], tri[:, 2] - tri[:, 0])
    for k in range(3):
        np.add.at(nrm, idx[:, k], fn)
    nrm /= np.linalg.norm(nrm, axis=1, keepdims=True) + 1e-9
    # Make sure the normals face outwards (away from the section's centre)
    centre = rings.mean(axis=1)[np.repeat(np.arange(S), P)]
    out = pos - centre
    out[:, 2] = 0
    if np.sum(np.einsum("ij,ij->i", nrm, out)) < 0:
        nrm = -nrm
        idx = idx[:, ::-1]
    add(mat, pos, nrm, idx.reshape(-1))
    # Flat end caps
    for s, sign in ((0, -1.0), (S - 1, 1.0)):
        ring = rings[s]
        c = ring.mean(axis=0)
        cp = np.vstack([c, ring])
        cn = np.tile([0, 0, sign], (P + 1, 1))
        ci = []
        for p in range(P):
            a, b = 1 + p, 1 + (p + 1) % P
            ci += [0, a, b] if sign > 0 else [0, b, a]
        add(mat, cp, cn, ci)


def box(mat, cx, cy, cz, sx, sy, sz):
    """Axis-aligned box centred at (cx, cy, cz) with full sizes (sx, sy, sz)."""
    hx, hy, hz = sx / 2, sy / 2, sz / 2
    faces = [
        ((1, 0, 0), [(hx, -hy, -hz), (hx, hy, -hz), (hx, hy, hz), (hx, -hy, hz)]),
        ((-1, 0, 0), [(-hx, -hy, hz), (-hx, hy, hz), (-hx, hy, -hz), (-hx, -hy, -hz)]),
        ((0, 1, 0), [(-hx, hy, -hz), (-hx, hy, hz), (hx, hy, hz), (hx, hy, -hz)]),
        ((0, -1, 0), [(-hx, -hy, hz), (-hx, -hy, -hz), (hx, -hy, -hz), (hx, -hy, hz)]),
        ((0, 0, 1), [(-hx, -hy, hz), (hx, -hy, hz), (hx, hy, hz), (-hx, hy, hz)]),
        ((0, 0, -1), [(hx, -hy, -hz), (-hx, -hy, -hz), (-hx, hy, -hz), (hx, hy, -hz)]),
    ]
    pos, nrm, idx = [], [], []
    for n, quad in faces:
        k = len(pos)
        for x, y, z in quad:
            pos.append((cx + x, cy + y, cz + z))
            nrm.append(n)
        idx += [k, k + 1, k + 2, k, k + 2, k + 3]
    add(mat, pos, nrm, idx)


def cylinder_x(mat, cx, cy, cz, radius, x0, x1, seg=28, caps=True, ring_inner=None):
    """Cylinder along X from x0 to x1 (side and optional caps)."""
    pos, nrm, idx = [], [], []
    for k in range(seg + 1):
        a = 2 * math.pi * k / seg
        y, z = math.cos(a), math.sin(a)
        for x in (x0, x1):
            pos.append((cx + x, cy + radius * y, cz + radius * z))
            nrm.append((0, y, z))
    for k in range(seg):
        a, b, c, d = 2 * k, 2 * k + 1, 2 * k + 2, 2 * k + 3
        idx += [a, c, b, b, c, d]
    add(mat, pos, nrm, idx)
    if caps:
        for x, sx in ((x0, -1), (x1, 1)):
            cp, cn, ci = [(cx + x, cy, cz)], [(sx, 0, 0)], []
            for k in range(seg):
                a = 2 * math.pi * k / seg
                cp.append((cx + x, cy + radius * math.cos(a), cz + radius * math.sin(a)))
                cn.append((sx, 0, 0))
            for k in range(seg):
                a, b = 1 + k, 1 + (k + 1) % seg
                ci += [0, b, a] if sx > 0 else [0, a, b]
            add(mat, cp, cn, ci)


# ---------------- The car ----------------
L, W = 4.95, 1.97
HW = W / 2
WB = 2.85          # wheelbase
FZ = 1.42          # front axle z (front of car at +L/2)
RZ = FZ - WB       # rear axle z
TR = 0.40          # tyre radius
TW = 0.28          # tyre width
TRACK = 1.64

# Lower body: bumper to tail, tall and squared off like a body-on-frame 4x4.
#           z      halfwidth bottom top    r_top r_bot
loft("Body", [
    (2.475, 0.86, 0.48, 0.92, 0.10, 0.08),
    (2.43, 0.93, 0.42, 1.06, 0.12, 0.08),
    (2.30, 0.965, 0.40, 1.11, 0.12, 0.08),
    (1.80, 0.985, 0.40, 1.13, 0.12, 0.08),
    (0.20, 0.985, 0.40, 1.15, 0.12, 0.08),
    (-2.10, 0.98, 0.42, 1.15, 0.12, 0.08),
    (-2.40, 0.95, 0.46, 1.13, 0.12, 0.08),
    (-2.475, 0.90, 0.50, 1.10, 0.10, 0.08),
])

# Bonnet bulge (slightly raised centre)
loft("Body", [
    (2.30, 0.70, 1.08, 1.135, 0.04, 0.01),
    (0.95, 0.72, 1.10, 1.16, 0.04, 0.01),
])

# Glasshouse: windscreen rakes back from z=0.95, near-vertical tailgate glass.
loft("Glass", [
    (0.92, 0.90, 1.13, 1.16, 0.05, 0.02),
    (0.62, 0.86, 1.13, 1.62, 0.10, 0.02),
    (0.38, 0.84, 1.13, 1.80, 0.12, 0.02),
    (-2.05, 0.83, 1.13, 1.80, 0.12, 0.02),
    (-2.30, 0.84, 1.13, 1.70, 0.10, 0.02),
    (-2.40, 0.88, 1.13, 1.20, 0.05, 0.02),
])
# Roof panel over the glass
loft("Body", [
    (0.36, 0.82, 1.79, 1.86, 0.06, 0.01),
    (-2.28, 0.81, 1.79, 1.86, 0.06, 0.01),
])
# Pillars (body colour) splitting the side glass
for z in (0.50, -0.45, -1.45):
    box("Body", HW - 0.15, 1.47, z, 0.05, 0.62, 0.09)
    box("Body", -HW + 0.15, 1.47, z, 0.05, 0.62, 0.09)
# Roof rails
for x in (0.62, -0.62):
    box("Trim", x, 1.90, -0.95, 0.05, 0.05, 2.5)
    for z in (0.20, -2.10):
        box("Trim", x, 1.875, z, 0.06, 0.04, 0.10)

# Wheel arch flares and lower cladding
for z in (FZ, RZ):
    for side in (1, -1):
        x = side * (HW + 0.005)
        box("Trim", x, 0.86, z, 0.05, 0.10, 1.02)
        box("Trim", x, 0.70, z + 0.53, 0.05, 0.36, 0.08)
        box("Trim", x, 0.70, z - 0.53, 0.05, 0.36, 0.08)
for side in (1, -1):
    box("Trim", side * (HW + 0.005), 0.47, (FZ + RZ) / 2, 0.05, 0.12, WB - 1.10)   # rocker
    box("Chrome", side * (HW + 0.01), 1.00, (FZ + RZ) / 2 + 0.15, 0.02, 0.025, 1.4)  # belt line
    box("Body", side * (HW + 0.06), 1.25, 0.70, 0.12, 0.10, 0.16)  # mirror
    box("Trim", side * (HW + 0.02), 1.21, 0.70, 0.05, 0.06, 0.10)  # mirror arm
    box("Trim", side * HW, 0.93, 0.05, 0.03, 0.025, 0.14)          # door handle front
    box("Trim", side * HW, 0.93, -1.00, 0.03, 0.025, 0.14)         # door handle rear

# Front: grille, bumper, lights
box("Trim", 0, 0.86, 2.47, 0.92, 0.22, 0.06)
for y in (0.79, 0.86, 0.93):
    box("Chrome", 0, y, 2.505, 0.90, 0.025, 0.02)
box("Trim", 0, 0.50, 2.47, 1.80, 0.18, 0.06)          # lower bumper
box("Trim", 0, 0.40, 2.30, 1.20, 0.06, 0.30)          # bash plate
for side in (1, -1):
    box("HeadLight", side * 0.68, 0.97, 2.47, 0.40, 0.12, 0.06)
    box("Amber", side * 0.86, 0.86, 2.47, 0.12, 0.05, 0.05)
    box("HeadLight", side * 0.70, 0.55, 2.49, 0.16, 0.06, 0.03)  # fog light

# Rear: tail lights, bumper, number plate recess, spare-free tailgate
for side in (1, -1):
    box("TailLight", side * 0.84, 1.02, -2.47, 0.20, 0.30, 0.05)
    box("TailLight", side * 0.55, 1.08, -2.475, 0.42, 0.08, 0.04)
box("Trim", 0, 0.55, -2.47, 1.86, 0.18, 0.08)
box("Trim", 0, 0.86, -2.48, 0.52, 0.14, 0.02)
box("Chrome", 0, 1.10, -2.485, 0.40, 0.03, 0.02)

# Wheels
for z in (FZ, RZ):
    for side in (1, -1):
        cx = side * TRACK / 2
        x0, x1 = -TW / 2, TW / 2
        cylinder_x("Tyre", cx, TR, z, TR, x0, x1, seg=32)
        rim_x = (x1 + 0.006) if side > 0 else (x0 - 0.006)
        cylinder_x("Rim", cx, TR, z, 0.25, rim_x - 0.004 * side, rim_x, seg=24)
        # Spokes
        for k in range(6):
            a = 2 * math.pi * k / 6
            sz, sy = 0.40 * 0.5, 0.05
            box("Rim", cx + rim_x + 0.004 * side, TR + 0.12 * math.cos(a), z + 0.12 * math.sin(a), 0.01, sy, sy)
        cylinder_x("Chrome", cx, TR, z, 0.06, rim_x, rim_x + 0.015 * side, seg=16)
# Underbody / axles so the gap under the car is not see-through
box("Trim", 0, 0.42, (FZ + RZ) / 2, 1.20, 0.10, 3.6)
for z in (FZ, RZ):
    cylinder_x("Trim", 0, TR, z, 0.07, -TRACK / 2, TRACK / 2, seg=12)


# ---------------- Write GLB ----------------
def write_glb(path):
    bin_parts, buffer_views, accessors, meshes, nodes, materials = [], [], [], [], [], []
    offset = 0

    def push(arr, target):
        nonlocal offset
        data = arr.tobytes()
        pad = (-len(data)) % 4
        bin_parts.append(data + b"\0" * pad)
        buffer_views.append({"buffer": 0, "byteOffset": offset, "byteLength": len(data), "target": target})
        offset += len(data) + pad
        return len(buffer_views) - 1

    for mi, (name, (col, metal, rough, emis)) in enumerate(MATERIALS.items()):
        m = {"name": name, "pbrMetallicRoughness": {"baseColorFactor": col + [1.0], "metallicFactor": metal, "roughnessFactor": rough}}
        if emis:
            m["emissiveFactor"] = emis
        materials.append(m)
        items = parts[name]
        if not items:
            continue
        P, N, I, base = [], [], [], 0
        for p, n, i in items:
            P.append(p); N.append(n); I.append(i + base); base += len(p)
        P = np.vstack(P).astype(np.float32)
        N = np.vstack(N).astype(np.float32)
        N /= np.linalg.norm(N, axis=1, keepdims=True) + 1e-9
        I = np.concatenate(I).astype(np.uint32)
        pv = push(P, 34962); nv = push(N, 34962); iv = push(I, 34963)
        accessors.append({"bufferView": pv, "componentType": 5126, "count": len(P), "type": "VEC3",
                          "min": P.min(0).tolist(), "max": P.max(0).tolist()})
        pa = len(accessors) - 1
        accessors.append({"bufferView": nv, "componentType": 5126, "count": len(N), "type": "VEC3"})
        na = len(accessors) - 1
        accessors.append({"bufferView": iv, "componentType": 5125, "count": len(I), "type": "SCALAR"})
        ia = len(accessors) - 1
        meshes.append({"name": name, "primitives": [{"attributes": {"POSITION": pa, "NORMAL": na}, "indices": ia, "material": mi}]})
        nodes.append({"name": name, "mesh": len(meshes) - 1})

    gltf = {
        "asset": {"version": "2.0", "generator": "make_car_model.py"},
        "scene": 0,
        "scenes": [{"nodes": list(range(len(nodes)))}],
        "nodes": nodes, "meshes": meshes, "materials": materials,
        "accessors": accessors, "bufferViews": buffer_views,
        "buffers": [{"byteLength": offset}],
    }
    js = json.dumps(gltf, separators=(",", ":")).encode()
    js += b" " * ((-len(js)) % 4)
    binb = b"".join(bin_parts)
    total = 12 + 8 + len(js) + 8 + len(binb)
    with open(path, "wb") as f:
        f.write(struct.pack("<III", 0x46546C67, 2, total))
        f.write(struct.pack("<II", len(js), 0x4E4F534A)); f.write(js)
        f.write(struct.pack("<II", len(binb), 0x004E4942)); f.write(binb)
    return total


if __name__ == "__main__":
    OUT.parent.mkdir(parents=True, exist_ok=True)
    size = write_glb(OUT)
    print(f"wrote {OUT} ({size // 1024} KB)")
    if "--preview" in sys.argv:
        import matplotlib
        matplotlib.use("Agg")
        import matplotlib.pyplot as plt
        from mpl_toolkits.mplot3d.art3d import Poly3DCollection
        col = {k: np.clip(np.array(v[0]) ** (1 / 2.2), 0, 1) for k, v in MATERIALS.items()}
        light = np.array([0.4, 0.8, 0.45]); light /= np.linalg.norm(light)
        fig = plt.figure(figsize=(14, 7))
        for k, (el, az) in enumerate([(18, 35), (10, 150)]):
            ax = fig.add_subplot(1, 2, k + 1, projection="3d")
            for name, items in parts.items():
                for p, n, i in items:
                    tris = p[i.reshape(-1, 3)]
                    fn = np.cross(tris[:, 1] - tris[:, 0], tris[:, 2] - tris[:, 0])
                    fn /= np.linalg.norm(fn, axis=1, keepdims=True) + 1e-9
                    shade = 0.35 + 0.65 * np.clip(fn @ light, 0, 1)
                    cols = np.clip(col[name][None, :] * shade[:, None] + (0.08 if name == "Glass" else 0), 0, 1)
                    # matplotlib: x=car X, y=car Z, z=car Y
                    pc = Poly3DCollection(tris[:, :, [0, 2, 1]], facecolors=cols, edgecolors="none")
                    ax.add_collection3d(pc)
            ax.set_xlim(-2.5, 2.5); ax.set_ylim(-2.5, 2.5); ax.set_zlim(0, 5)
            ax.set_box_aspect((1, 1, 1)); ax.view_init(el, az); ax.axis("off")
        plt.tight_layout()
        plt.savefig("/home/claude/car_preview.png", dpi=80)
        print("preview saved")
