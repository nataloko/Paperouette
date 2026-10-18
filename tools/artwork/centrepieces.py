"""The bundled centrepieces: round, lit pictures that sit at the centre of rotation.

Each renderer returns a straight (not premultiplied) RGBA image of the same edge, with
the object centred, an anti-aliased edge, and alpha exactly 0 around the border of the
square. They are drawn over moving artwork at a few hundred pixels, so each is lit from
the upper left and carries a specular highlight and a faint rim. Everything is seeded
from fixed values; nothing here reads the clock or the machine.
"""

from __future__ import annotations

import math
from typing import Callable, Sequence

import numpy as np
from PIL import Image

from .core import blend, image_from_array, parse_color, rng_for, smoothstep
from .mascots import MASCOTS

SEED = 5101
EDGE = 1024
SUPERSAMPLE = 2

# Towards the viewer, to the left and above: y grows downwards in an image.
LIGHT = np.asarray((-0.52, -0.62, 0.59), dtype=np.float32)
LIGHT /= np.linalg.norm(LIGHT)
HALF = LIGHT + np.asarray((0.0, 0.0, 1.0), dtype=np.float32)
HALF /= np.linalg.norm(HALF)


def _grid(size: int) -> tuple[np.ndarray, np.ndarray, np.ndarray]:
    axis = (np.arange(size, dtype=np.float32) + np.float32(0.5) - size / 2.0) / (size / 2.0)
    x, y = np.meshgrid(axis, axis)
    return x, y, np.hypot(x, y, dtype=np.float32)


def _coverage(radius: np.ndarray, edge: float, size: int) -> np.ndarray:
    """One pixel of anti-aliasing at the disc's edge."""
    return np.clip((edge - radius) * (size / 2.0) + 0.5, 0.0, 1.0)


def _waves(
    x: np.ndarray,
    y: np.ndarray,
    rng: np.random.Generator,
    *,
    count: int = 9,
    base: float = 3.0,
    gain: float = 0.62,
    lacunarity: float = 1.85,
) -> np.ndarray:
    """Smooth noise in roughly -1..1 from sines in random directions."""
    total = np.zeros_like(x)
    amplitude, frequency, norm = 1.0, base, 0.0
    for _ in range(count):
        angle = float(rng.uniform(0.0, 2.0 * math.pi))
        phase = float(rng.uniform(0.0, 2.0 * math.pi))
        total += amplitude * np.sin(
            frequency * (math.cos(angle) * x + math.sin(angle) * y) + phase
        )
        norm += amplitude
        amplitude *= gain
        frequency *= lacunarity
    return total / norm


def _unit(nx: np.ndarray, ny: np.ndarray, nz: np.ndarray):
    length = np.sqrt(nx * nx + ny * ny + nz * nz) + np.float32(1e-6)
    return nx / length, ny / length, nz / length


def _lambert(nx, ny, nz, wrap: float = 0.15) -> np.ndarray:
    dot = nx * LIGHT[0] + ny * LIGHT[1] + nz * LIGHT[2]
    return np.clip((dot + wrap) / (1.0 + wrap), 0.0, 1.0)


def _specular(nx, ny, nz, shininess: float) -> np.ndarray:
    dot = np.clip(nx * HALF[0] + ny * HALF[1] + nz * HALF[2], 0.0, 1.0)
    return dot**shininess


def _sphere(radius_fraction: float, size: int):
    x, y, r = _grid(size)
    u, v = x / radius_fraction, y / radius_fraction
    rr = np.hypot(u, v, dtype=np.float32)
    z = np.sqrt(np.clip(1.0 - rr * rr, 0.0, 1.0), dtype=np.float32)
    return x, y, r, u, v, rr, z


def _rim_light(z, strength: float, color: np.ndarray) -> np.ndarray:
    """A faint glow just inside the edge."""
    return (strength * (1.0 - z) ** 3.0)[..., None] * color


def _finish(rgb: np.ndarray, alpha: np.ndarray) -> Image.Image:
    rgba = np.concatenate((np.clip(rgb, 0.0, 1.0), alpha[..., None]), axis=2)
    image = image_from_array(rgba, mode="RGBA")
    if image.width != EDGE:
        image = image.resize((EDGE, EDGE), Image.Resampling.LANCZOS)
    # Resampling can leave a trace of alpha at the border; the edge is exactly clear.
    pixels = np.asarray(image).copy()
    pixels[:2, :, 3] = pixels[-2:, :, 3] = 0
    pixels[:, :2, 3] = pixels[:, -2:, 3] = 0
    return Image.fromarray(pixels, mode="RGBA")


# --------------------------------------------------------------------------------------------
# Renderers
# --------------------------------------------------------------------------------------------


def brass_hub(size: int, colors: Sequence[str]) -> Image.Image:
    """A turned brass disc: concentric grooves, a bevelled rim and a domed central boss."""
    brass, shadow, bright = (parse_color(c) for c in colors)
    rng = rng_for(SEED, "brass_hub")
    x, y, r = _grid(size)
    edge = 0.93
    rx, ry = x / (r + 1e-6), y / (r + 1e-6)
    rim = r / edge

    # Height profile along the radius, as a slope: the bevel, a recessed channel, the boss.
    slope = np.zeros_like(r)
    bevel = smoothstep(0.80, 0.84, rim) * (1.0 - smoothstep(0.985, 1.0, rim))
    slope += 1.6 * bevel                                  # outer chamfer faces outwards
    inner = smoothstep(0.66, 0.68, rim) * (1.0 - smoothstep(0.70, 0.72, rim))
    slope -= 1.1 * inner                                  # a shallow channel
    boss_edge = 0.20
    boss = np.clip(r / boss_edge, 0.0, 1.0)
    on_boss = r < boss_edge
    slope = np.where(on_boss, 1.5 * boss / np.sqrt(np.clip(1.0 - boss * boss * 0.9, 0.05, 1.0)), slope)
    ring = smoothstep(boss_edge, boss_edge + 0.006, r) * (1.0 - smoothstep(boss_edge + 0.012, boss_edge + 0.02, r))
    slope += 1.4 * ring

    nx, ny, nz = _unit(-slope * rx, -slope * ry, np.ones_like(r))
    diffuse = _lambert(nx, ny, nz, 0.35)

    # Machined grooves: fine radial banding, uneven, tighter outside the channel.
    groove_count = 150.0
    wobble = 0.5 * _waves(x * 3.0, y * 3.0, rng, count=5, base=2.0)
    grooves = 0.5 + 0.5 * np.sin(2.0 * math.pi * (groove_count * r + wobble))
    scratches = _waves(x * 6.0, y * 6.0, rng, count=7, base=40.0, gain=0.8)
    flat = ~on_boss & (bevel < 0.01) & (inner < 0.01)
    texture = np.where(flat, 0.86 + 0.14 * grooves + 0.03 * scratches, 1.0)

    # Anisotropic highlight: grooves run round the disc, so light spreads across them and
    # gathers in two lobes along the direction of the light.
    tangent_x, tangent_y = -ry, rx
    t_dot_h = tangent_x * HALF[0] + tangent_y * HALF[1]
    aniso = np.clip(1.0 - t_dot_h * t_dot_h, 0.0, 1.0) ** 14.0
    aniso *= 0.5 + 0.5 * grooves
    aniso *= smoothstep(0.02, 0.5, r)

    albedo = blend(shadow, brass, np.clip(diffuse, 0.0, 1.0)[..., None])
    rgb = albedo * (0.55 + 0.6 * diffuse)[..., None] * texture[..., None]
    sharp = _specular(nx, ny, nz, 70.0)
    rgb = rgb + bright * (0.55 * aniso * np.where(flat, 1.0, 0.4))[..., None]
    rgb = rgb + bright * (0.9 * sharp * np.where(flat, 0.25, 1.0))[..., None]
    # Contact darkening where the chamfer turns away, then a thin dark edge line.
    rgb *= (1.0 - 0.5 * smoothstep(0.97, 1.0, rim))[..., None]
    alpha = _coverage(r, edge, size)
    return _finish(rgb, alpha)


def pearl(size: int, colors: Sequence[str]) -> Image.Image:
    """A pearl: soft body colour with a thin-film sheen that shifts hue with the angle."""
    base, tint_a, tint_b = (parse_color(c) for c in colors)
    rng = rng_for(SEED, "pearl")
    x, y, r, u, v, rr, z = _sphere(0.90, size)
    nx, ny, nz = _unit(u, v, z)
    diffuse = _lambert(nx, ny, nz, 0.5)

    swirl = _waves(u * 1.4, v * 1.4, rng, count=6, base=2.2)
    facing = np.clip(nx * LIGHT[0] + ny * LIGHT[1] + nz * LIGHT[2], -1.0, 1.0)
    phase = 1.3 * (1.0 - z) + 0.6 * facing + 0.2 * swirl
    mix = 0.5 + 0.5 * np.sin(2.0 * math.pi * phase)
    film = blend(tint_a[None, None, :] * np.ones((size, size, 1), np.float32), tint_b, mix)
    sheen_weight = 0.30 + 0.60 * (1.0 - z) ** 1.2
    body = blend(base[None, None, :] * np.ones((size, size, 1), np.float32), film, sheen_weight)
    rgb = body * (0.60 + 0.40 * diffuse)[..., None]
    fine = _waves(u * 9.0, v * 9.0, rng, count=5, base=6.0, gain=0.7)
    rgb *= (1.0 + 0.012 * fine)[..., None]
    # A broad soft highlight and a small sharp one, plus bounce light low on the far side.
    rgb += np.ones(3, np.float32) * (0.12 * _specular(nx, ny, nz, 18.0))[..., None]
    rgb += np.ones(3, np.float32) * (0.9 * _specular(nx, ny, nz, 500.0))[..., None]
    bounce = np.clip(nx * 0.55 + ny * 0.62 + 0.1, 0.0, 1.0) ** 3.0 * (1.0 - z) ** 0.8
    rgb += tint_a * (0.18 * bounce)[..., None]
    rgb += _rim_light(z, 0.18, tint_b)
    alpha = _coverage(rr, 1.0, size)
    return _finish(rgb, alpha)


def moon(size: int, colors: Sequence[str]) -> Image.Image:
    """A matte, cool grey moon: soft maria, craters shaded as bowls, a few with rays."""
    highland, mare = (parse_color(c) for c in colors)
    rng = rng_for(SEED, "moon")
    x, y, r, u, v, rr, z = _sphere(0.90, size)
    ones = np.ones((size, size, 1), np.float32)

    height = np.zeros_like(u)
    floors = np.zeros_like(u)
    rays = np.zeros_like(u)
    count = 320
    radii = np.minimum(0.014 * (1.0 / rng.uniform(0.03, 1.0, count)) ** 1.05, 0.13)
    radii = np.sort(radii)[::-1]
    for index, angular in enumerate(radii):
        while True:
            c = rng.normal(size=3)
            c /= np.linalg.norm(c)
            if c[2] > -0.15:
                break
        cu, cv, cz = float(c[0]), float(c[1]), float(c[2])
        reach = (3.2 if index < 3 else 1.6) * angular + 0.02
        half = int(reach * size / 2.0) + 2
        px = int(round((cu * 0.90 + 1.0) * size / 2.0))
        py = int(round((cv * 0.90 + 1.0) * size / 2.0))
        x0, x1 = max(0, px - half), min(size, px + half)
        y0, y1 = max(0, py - half), min(size, py + half)
        if x0 >= x1 or y0 >= y1:
            continue
        su, sv, sz = u[y0:y1, x0:x1], v[y0:y1, x0:x1], z[y0:y1, x0:x1]
        d = np.arccos(np.clip(su * cu + sv * cv + sz * cz, -1.0, 1.0)) / angular
        # A bowl with a flattish floor and a narrow raised lip; small ones are shallower.
        inside = np.clip(1.0 - d * d, 0.0, 1.0)
        bowl = -inside ** 0.3
        lip = np.exp(-(((d - 1.0) / 0.16) ** 2))
        depth = angular ** 0.9 * (0.3 if angular < 0.05 else 0.5)
        height[y0:y1, x0:x1] += depth * (bowl + 0.12 * lip)
        floors[y0:y1, x0:x1] -= 0.12 * inside ** 0.5 * np.clip(angular * 10.0, 0.0, 1.0)
        floors[y0:y1, x0:x1] += 0.06 * lip * np.clip(angular * 10.0, 0.0, 1.0)
        if index < 3:
            # Ejecta: a pale halo with a few streaks running out from the rim.
            theta = np.arctan2(sv - cv, su - cu)
            spokes = np.clip(np.cos(theta * 7.0 + float(rng.uniform(0, 6.28))) * 0.5 + 0.5, 0.0, 1.0) ** 3.0
            fall = np.exp(-np.clip(d - 1.0, 0.0, None) / 1.4) * (d > 1.0)
            rays[y0:y1, x0:x1] += fall * (0.35 + 0.65 * spokes) * 0.3

    regolith = _waves(u * 0.9, v * 0.9, rng, count=7, base=1.6, gain=0.55)
    mottling = _waves(u * 6.0, v * 6.0, rng, count=8, base=8.0, gain=0.8)
    gy, gx = np.gradient(height)
    gx *= size / 2.0
    gy *= size / 2.0
    nx, ny, nz = _unit(u - 0.40 * gx, v - 0.40 * gy, z)
    diffuse = _lambert(nx, ny, nz, 0.30)

    maria = smoothstep(-0.10, 0.28, regolith + 0.10 * _waves(u * 3.0, v * 3.0, rng, count=6, base=3.0))
    albedo = blend(highland * ones, mare, maria * 1.0)
    albedo = albedo * (1.0 + np.clip(floors, -0.3, 0.12) + np.clip(rays, 0.0, 0.25) + 0.035 * mottling)[..., None]
    rgb = albedo * (0.10 + 1.0 * diffuse)[..., None]
    rgb *= (0.75 + 0.25 * z ** 0.5)[..., None]
    alpha = _coverage(rr, 1.0, size)
    return _finish(rgb, alpha)


def gas_giant(size: int, colors: Sequence[str]) -> Image.Image:
    """A banded gas giant: turbulent belts, one storm, a thin hazy edge. No rings."""
    *belts, storm_color = (parse_color(c) for c in colors)
    rng = rng_for(SEED, "gas_giant")
    x, y, r, u, v, rr, z = _sphere(0.90, size)
    nx, ny, nz = _unit(u, v, z)
    longitude = np.arctan2(u, np.maximum(z, 1e-3))

    turbulence = _waves(longitude * 1.3, v * 4.0, rng, count=8, base=2.5)
    shear = 0.05 * np.sin(v * 17.0 + 2.0 * turbulence)
    lat = v + shear + 0.035 * turbulence
    band = 0.5 + 0.5 * np.sin(lat * 15.0 + 0.8 * np.sin(lat * 5.3))
    band = 0.7 * band + 0.3 * (0.5 + 0.5 * np.sin(lat * 33.0 + 1.7 * turbulence))

    # A storm: an oval that drags the bands round it.
    su, sv = -0.30, 0.34
    du, dv = (u - su) / 0.25, (v - sv) / 0.13
    oval = du * du + dv * dv
    angle = np.arctan2(dv, du)
    swirl = np.where(oval < 2.2, 1.0 - oval / 2.2, 0.0)
    band = band + 0.25 * swirl * np.sin(angle * 2.0 + oval * 6.0)
    band = np.clip(band, 0.0, 1.0)

    palette = np.stack(belts, axis=0)
    positions = np.linspace(0.0, 1.0, len(belts))
    rgb = np.stack([np.interp(band, positions, palette[:, c]) for c in range(3)], axis=-1).astype(np.float32)
    rgb = blend(rgb, storm_color, (0.85 * smoothstep(1.0, 0.25, oval))[..., None] * np.ones((1, 1, 1)))
    rgb *= (1.0 + 0.05 * _waves(longitude * 6.0, v * 22.0, rng, count=6, base=4.0))[..., None]

    diffuse = _lambert(nx, ny, nz, 0.10)
    rgb = rgb * (0.10 + 1.0 * diffuse)[..., None]
    rgb += np.ones(3, np.float32) * (0.10 * _specular(nx, ny, nz, 40.0))[..., None]
    haze = (1.0 - z) ** 2.5
    rgb = blend(rgb, belts[0][None, None, :] * 0.8 * (0.2 + diffuse[..., None]), (0.35 * haze)[..., None])
    rgb += _rim_light(z, 0.12, belts[0] * 0.8)
    alpha = _coverage(rr, 1.0, size)
    return _finish(rgb, alpha)


def sun(size: int, colors: Sequence[str]) -> Image.Image:
    """A glowing star: limb darkened, evenly grained, with a narrow corona that is gone before the border."""
    core, edge_color, glow = (parse_color(c) for c in colors)
    rng = rng_for(SEED, "sun")
    disc = 0.80
    x, y, r, u, v, rr, z = _sphere(disc, size)
    ones = np.ones((size, size, 1), np.float32)

    # Limb darkening: whitish at the centre, deep orange at the edge.
    mu = z
    base = blend(edge_color * ones, core, (mu ** 1.2)[..., None])
    limb = 0.55 + 0.45 * mu ** 0.6
    grain = _waves(u, v, rng, count=16, base=45.0, gain=0.9, lacunarity=1.35)
    coarse = _waves(u, v, rng, count=8, base=14.0, gain=0.85, lacunarity=1.3)
    rgb = base * (limb * (1.0 + 0.06 * grain + 0.03 * coarse))[..., None]
    spots = np.zeros_like(u)
    for su, sv, sr in ((0.30, -0.18, 0.055), (0.18, -0.28, 0.035), (-0.34, 0.30, 0.045)):
        d2 = ((u - su) ** 2 + (v - sv) ** 2) / (sr * sr)
        spots += np.exp(-d2 * 2.5) + 0.35 * np.exp(-d2 * 0.35)
    rgb *= (1.0 - 0.55 * np.clip(spots, 0.0, 1.0) * (0.5 + 0.5 * mu))[..., None]
    disc_alpha = _coverage(rr, 1.0, size)

    # A narrow glow outside the limb, fading to nothing well inside the square.
    angle = np.arctan2(y, x)
    t = np.clip((r - disc) / 0.165, 0.0, 1.0)
    streaks = 0.80 + 0.20 * np.sin(angle * 9.0 + 0.7) * np.sin(angle * 4.0 - 1.1)
    corona = (np.exp(-t * 2.6) * 0.95 + 0.3 * np.exp(-t * 9.0)) * streaks * (1.0 - smoothstep(0.55, 1.0, t))
    corona_alpha = np.clip(corona * (r >= disc * 0.97), 0.0, 1.0)
    corona_color = blend(glow * ones, core, np.exp(-t * 5.0)[..., None])

    alpha = disc_alpha + corona_alpha * (1.0 - disc_alpha)
    premultiplied = rgb * disc_alpha[..., None] + corona_color * (corona_alpha * (1.0 - disc_alpha))[..., None]
    color = premultiplied / np.maximum(alpha, 1e-5)[..., None]
    return _finish(color, alpha)


def glass_marble(size: int, colors: Sequence[str]) -> Image.Image:
    """A clear glass sphere holding twisted ribbons of colour, with a strong highlight."""
    ribbon_colors = [parse_color(c) for c in colors]
    rng = rng_for(SEED, "glass_marble")
    x, y, r, u, v, rr, z = _sphere(0.90, size)
    nx, ny, nz = _unit(u, v, z)

    # The glass bends what is behind it: look up the ribbons slightly bunched inwards.
    pull = 1.0 + 0.22 * (1.0 - z) ** 1.5
    lu, lv = u / pull, v / pull
    inside = np.clip(1.0 - (lu * lu + lv * lv), 0.0, 1.0)
    depth = np.sqrt(inside)

    count = len(ribbon_colors)
    turns = 1.15
    layers = []
    for index, color in enumerate(ribbon_colors):
        phase = 2.0 * math.pi * index / count
        angle = lv * turns * math.pi + phase
        centre = 0.40 * np.sin(angle) * np.sqrt(np.clip(inside + 0.12, 0.0, 1.0))
        facing = np.cos(angle)
        half = 0.035 + 0.13 * np.abs(facing)
        wave = 0.012 * _waves(lu * 3.0, lv * 3.0, rng, count=4, base=3.0)
        coverage = 1.0 - smoothstep(half * 0.80, half, np.abs(lu - centre + wave))
        coverage *= (inside > 0.02) * smoothstep(0.0, 0.05, inside)
        front = 0.5 + 0.5 * np.tanh(facing * 4.0)
        layers.append((coverage, color, front))

    rgb = np.zeros((size, size, 3), np.float32)
    ribbon_alpha = np.zeros((size, size), np.float32)
    for coverage, color, front in layers:
        shaded = color[None, None, :] * (0.78 + 0.35 * front)[..., None]
        shaded = blend(shaded, np.ones(3, np.float32) * 0.92, (0.28 * (1.0 - front))[..., None] * np.ones((1, 1, 1)))
        rgb = blend(rgb, shaded, coverage)
        ribbon_alpha = np.maximum(ribbon_alpha, coverage)
    # The inside of the glass: ribbons shaded as if round, darker towards the edge.
    inner_light = 0.52 + 0.55 * _lambert(nx, ny, nz, 0.4)
    rgb *= (inner_light * (0.62 + 0.38 * depth))[..., None]

    fresnel = (1.0 - z) ** 2.6
    glass_tint = np.asarray((0.82, 0.93, 1.0), np.float32)
    glass_alpha = np.clip(0.07 + 0.78 * fresnel, 0.0, 1.0)
    # Light gathered by the lens and thrown out on the far side from the light.
    caustic = np.clip(-(nx * LIGHT[0] + ny * LIGHT[1]), 0.0, 1.0) ** 2.0 * (1.0 - z) ** 0.7
    glass_rgb = glass_tint * (0.55 + 0.45 * _lambert(nx, ny, nz, 0.3))[..., None]
    glass_rgb = glass_rgb + np.asarray((1.0, 0.95, 0.85), np.float32) * (0.5 * caustic)[..., None]
    spec = np.clip(1.2 * _specular(nx, ny, nz, 260.0) + 0.35 * _specular(nx, ny, nz, 40.0), 0.0, 1.0)
    # A window reflection: a soft pale arc near the upper left edge.
    arc = np.exp(-((rr - 0.80) / 0.035) ** 2) * np.clip(-(u + v) / 1.2 - 0.25, 0.0, 1.0)
    spec = np.clip(spec + 0.55 * arc, 0.0, 1.0)

    glass_cover = glass_alpha * (1.0 - ribbon_alpha)
    alpha_inner = ribbon_alpha + glass_cover
    mixed = rgb * ribbon_alpha[..., None] + glass_rgb * glass_cover[..., None]
    color = mixed / np.maximum(alpha_inner, 1e-5)[..., None]
    # Highlights sit on top of everything and are themselves opaque white.
    color = blend(color, np.ones(3, np.float32), spec[..., None] * np.ones((1, 1, 1)))
    alpha_total = np.clip(alpha_inner + spec * (1.0 - alpha_inner), 0.0, 1.0)
    alpha = alpha_total * _coverage(rr, 1.0, size)
    return _finish(color, alpha)


RECIPES: dict[str, Callable[[int, Sequence[str]], Image.Image]] = {
    "brass_hub": brass_hub,
    "pearl": pearl,
    "moon": moon,
    "gas_giant": gas_giant,
    "sun": sun,
    "glass_marble": glass_marble,
    # The mascots draw their own figures; the finish is shared.
    **{
        name: (lambda size, colors, draw=draw: _finish(*draw(size, colors)))
        for name, draw in MASCOTS.items()
    },
}


def render_centrepiece(recipe: str, colors: Sequence[str]) -> Image.Image:
    """The finished [EDGE]-square image for [recipe], supersampled."""
    if recipe not in RECIPES:
        raise ValueError(f"unknown centrepiece recipe {recipe!r}")
    return RECIPES[recipe](EDGE * SUPERSAMPLE, colors)
