"""Mascot centrepieces: small cartoon characters standing on nothing.

Each mascot is built from signed distance fields (negative inside, in units where the
square spans -1..1 with y growing downwards) and painted back to front in flat cel
tones: a base, one shadow on the side away from the light, one highlight towards it,
and a darker line round every part. The outer edge carries a heavier line in the
character's own deepest colour, which is what keeps a white coat legible over pale
artwork with no border or shadow round it. The light comes from the upper left, as it
does for the other centrepieces.

A renderer returns straight RGB and alpha arrays at the size asked for; `centrepieces`
finishes them like its own. Nothing here is random.
"""

from __future__ import annotations

import math
from typing import Callable, Sequence

import numpy as np

from .core import blend, parse_color, smoothstep

# Unit vector towards the light, upper left.
LIGHT = (-0.6, -0.8)
# The cel offsets: how far a part is shifted to find its shadowed and lit edges.
SHADE_OFFSET = 0.055
LIGHT_OFFSET = 0.03
TONE_SOFTNESS = 0.010
LINE_WIDTH = 0.013
OUTLINE_WIDTH = 0.02
# A field this far outside a shape is as good as infinitely far for every use here.
FAR = 0.3

INK = np.asarray((0.16, 0.11, 0.22), np.float32)
WHITE = np.ones(3, np.float32)
# The outline for a character whose own darkest parts are near black: light enough to
# hold them apart from a black scene, dark enough to edge them against a pale one.
DUSK = np.asarray((0.36, 0.38, 0.52), np.float32)


# --------------------------------------------------------------------------------------------
# Fields
# --------------------------------------------------------------------------------------------


class Grid:
    """Pixel centres of a square image in -1..1, y down, or of a window onto one."""

    def __init__(self, size: int):
        self.size = size
        self.xs = self.ys = (np.arange(size, dtype=np.float32) + np.float32(0.5) - size / 2.0) / (size / 2.0)
        self.pixel = 2.0 / size
        self.slices = (slice(0, size), slice(0, size))

    @property
    def shape(self) -> tuple[int, int]:
        return self.ys.size, self.xs.size

    def window(self, bounds: tuple[float, float, float, float], margin: float) -> Grid:
        """The pixels within margin of bounds: all the painting a part can reach."""
        x0, y0, x1, y1 = bounds
        cols = np.nonzero((self.xs >= x0 - margin) & (self.xs <= x1 + margin))[0]
        rows = np.nonzero((self.ys >= y0 - margin) & (self.ys <= y1 + margin))[0]
        sub = Grid.__new__(Grid)
        sub.size, sub.pixel = self.size, self.pixel
        if cols.size == 0 or rows.size == 0:
            cols = rows = np.zeros(1, np.intp)
        sub.xs = self.xs[cols[0] : cols[-1] + 1]
        sub.ys = self.ys[rows[0] : rows[-1] + 1]
        sub.slices = (slice(rows[0], rows[-1] + 1), slice(cols[0], cols[-1] + 1))
        return sub

    def coverage(self, field: np.ndarray, soft: float = 0.0) -> np.ndarray:
        """Anti-aliased inside of a field, optionally with a wider soft edge."""
        width = max(self.pixel, soft)
        return np.clip(0.5 - field / width, 0.0, 1.0)


class Shape:
    """A signed distance field, evaluated only inside its bounds.

    Outside the bounds the field reads FAR, which every consumer treats as empty.
    """

    def __init__(self, fn: Callable[[np.ndarray, np.ndarray], np.ndarray], bounds: tuple[float, float, float, float]):
        self.fn = fn
        self.bounds = bounds

    def field(self, grid: Grid, dx: float = 0.0, dy: float = 0.0) -> np.ndarray:
        """The field at every pixel, with the shape moved by (dx, dy)."""
        out = np.full(grid.shape, FAR, np.float32)
        x0, y0, x1, y1 = self.bounds
        cols = np.nonzero((grid.xs >= x0 + dx - FAR) & (grid.xs <= x1 + dx + FAR))[0]
        rows = np.nonzero((grid.ys >= y0 + dy - FAR) & (grid.ys <= y1 + dy + FAR))[0]
        if cols.size == 0 or rows.size == 0:
            return out
        xs = grid.xs[cols[0] : cols[-1] + 1] - dx
        ys = grid.ys[rows[0] : rows[-1] + 1] - dy
        x, y = np.meshgrid(xs, ys)
        out[rows[0] : rows[-1] + 1, cols[0] : cols[-1] + 1] = np.minimum(self.fn(x, y), FAR)
        return out

    def __or__(self, other: Shape) -> Shape:
        return Shape(lambda x, y: np.minimum(self.fn(x, y), other.fn(x, y)), _hull(self.bounds, other.bounds))

    def __and__(self, other: Shape) -> Shape:
        return Shape(lambda x, y: np.maximum(self.fn(x, y), other.fn(x, y)), self.bounds)

    def __sub__(self, other: Shape) -> Shape:
        return Shape(lambda x, y: np.maximum(self.fn(x, y), -other.fn(x, y)), self.bounds)

    def blend(self, other: Shape, k: float) -> Shape:
        """A smooth union, filleting the join over about k."""

        def fn(x, y):
            a, b = self.fn(x, y), other.fn(x, y)
            h = np.clip(0.5 + 0.5 * (b - a) / k, 0.0, 1.0)
            return b * (1.0 - h) + a * h - k * h * (1.0 - h)

        return Shape(fn, _hull(self.bounds, other.bounds))

    def grow(self, amount: float) -> Shape:
        x0, y0, x1, y1 = self.bounds
        return Shape(lambda x, y: self.fn(x, y) - amount, (x0 - amount, y0 - amount, x1 + amount, y1 + amount))

    def mirrored(self) -> Shape:
        """Reflected left to right about the middle of the square."""
        x0, y0, x1, y1 = self.bounds
        return Shape(lambda x, y: self.fn(-x, y), (-x1, y0, -x0, y1))

    def moved(self, dx: float, dy: float) -> Shape:
        x0, y0, x1, y1 = self.bounds
        return Shape(lambda x, y: self.fn(x - dx, y - dy), (x0 + dx, y0 + dy, x1 + dx, y1 + dy))


def _hull(a, b):
    return (min(a[0], b[0]), min(a[1], b[1]), max(a[2], b[2]), max(a[3], b[3]))


def union(*shapes: Shape) -> Shape:
    result = shapes[0]
    for shape in shapes[1:]:
        result = result | shape
    return result


def _rotate(x, y, cx, cy, angle):
    c, s = math.cos(angle), math.sin(angle)
    px, py = x - cx, y - cy
    return c * px + s * py, -s * px + c * py


def circle(cx: float, cy: float, r: float) -> Shape:
    return Shape(lambda x, y: np.hypot(x - cx, y - cy) - r, (cx - r, cy - r, cx + r, cy + r))


def ellipse(cx: float, cy: float, rx: float, ry: float, angle: float = 0.0) -> Shape:
    """An ellipse turned by angle radians (clockwise on screen); the field is close to exact near the edge."""
    reach = max(rx, ry)

    def fn(x, y):
        px, py = _rotate(x, y, cx, cy, angle)
        k0 = np.hypot(px / rx, py / ry)
        k1 = np.hypot(px / (rx * rx), py / (ry * ry)) + 1e-6
        return k0 * (k0 - 1.0) / k1

    return Shape(fn, (cx - reach, cy - reach, cx + reach, cy + reach))


def box(cx: float, cy: float, hw: float, hh: float, radius: float = 0.0, angle: float = 0.0) -> Shape:
    """A rectangle of half size (hw, hh) with rounded corners."""
    reach = math.hypot(hw, hh)

    def fn(x, y):
        px, py = _rotate(x, y, cx, cy, angle)
        qx = np.abs(px) - hw + radius
        qy = np.abs(py) - hh + radius
        outside = np.hypot(np.maximum(qx, 0.0), np.maximum(qy, 0.0))
        return outside + np.minimum(np.maximum(qx, qy), 0.0) - radius

    return Shape(fn, (cx - reach, cy - reach, cx + reach, cy + reach))


def capsule(ax: float, ay: float, bx: float, by: float, ra: float, rb: float | None = None) -> Shape:
    """A segment thickened to ra at a and rb at b."""
    rb = ra if rb is None else rb
    vx, vy = bx - ax, by - ay
    length2 = vx * vx + vy * vy + 1e-9
    reach = max(ra, rb)

    def fn(x, y):
        px, py = x - ax, y - ay
        t = np.clip((px * vx + py * vy) / length2, 0.0, 1.0)
        return np.hypot(px - vx * t, py - vy * t) - (ra + (rb - ra) * t)

    return Shape(fn, (min(ax, bx) - reach, min(ay, by) - reach, max(ax, bx) + reach, max(ay, by) + reach))


def polygon(points: Sequence[tuple[float, float]]) -> Shape:
    """An exact field for a simple polygon."""
    pts = np.asarray(points, np.float32)

    def fn(x, y):
        d = np.full(x.shape, np.inf, np.float32)
        sign = np.ones(x.shape, np.float32)
        count = len(pts)
        for i in range(count):
            ax, ay = pts[i]
            bx, by = pts[i - 1]
            ex, ey = bx - ax, by - ay
            wx, wy = x - ax, y - ay
            t = np.clip((wx * ex + wy * ey) / (ex * ex + ey * ey), 0.0, 1.0)
            d = np.minimum(d, np.hypot(wx - ex * t, wy - ey * t))
            c1 = y >= ay
            c2 = y < by
            c3 = ex * wy > ey * wx
            flip = (c1 & c2 & c3) | (~c1 & ~c2 & ~c3)
            sign = np.where(flip, -sign, sign)
        return sign * d

    return Shape(fn, (float(pts[:, 0].min()), float(pts[:, 1].min()), float(pts[:, 0].max()), float(pts[:, 1].max())))


def _bezier(points: Sequence[tuple[float, float]], steps: int) -> np.ndarray:
    """Points along a cubic Bézier curve."""
    p = np.asarray(points, np.float64)
    t = np.linspace(0.0, 1.0, steps + 1)[:, None]
    return (
        (1 - t) ** 3 * p[0] + 3 * (1 - t) ** 2 * t * p[1] + 3 * (1 - t) * t * t * p[2] + t ** 3 * p[3]
    )


def stroke(points: Sequence[tuple[float, float]], r0: float, r1: float, steps: int = 48, bulge: float = 0.0) -> Shape:
    """A cubic Bézier stroke tapering from r0 to r1, swelling by bulge midway: a lock of hair, a tail.

    The curve is a chain of short tapered capsules, each evaluated only near itself, so
    it can be fine enough that the joins never show in the outline.
    """
    path = _bezier(points, steps)
    t = np.linspace(0.0, 1.0, steps + 1)
    radii = r0 + (r1 - r0) * t + bulge * np.sin(math.pi * t)
    reach = float(radii.max()) + FAR

    def fn(x, y):
        out = np.full(x.shape, FAR, np.float32)
        xs, ys = x[0, :], y[:, 0]
        for i in range(steps):
            (ax, ay), (bx, by) = path[i], path[i + 1]
            cols = np.nonzero((xs >= min(ax, bx) - reach) & (xs <= max(ax, bx) + reach))[0]
            rows = np.nonzero((ys >= min(ay, by) - reach) & (ys <= max(ay, by) + reach))[0]
            if cols.size == 0 or rows.size == 0:
                continue
            window = (slice(rows[0], rows[-1] + 1), slice(cols[0], cols[-1] + 1))
            segment = capsule(ax, ay, bx, by, radii[i], radii[i + 1]).fn(x[window], y[window])
            np.minimum(out[window], segment, out=out[window])
        return out

    lo, hi = path.min(axis=0), path.max(axis=0)
    r = float(radii.max())
    return Shape(fn, (lo[0] - r, lo[1] - r, hi[0] + r, hi[1] + r))


# --------------------------------------------------------------------------------------------
# Paint
# --------------------------------------------------------------------------------------------


def tones(color: np.ndarray, line: np.ndarray | None = None) -> dict[str, np.ndarray]:
    """A colour's cel tones: shadows lean cool, highlights warm, lines deep and saturated."""
    shade = color * np.asarray((0.80, 0.76, 0.90), np.float32)
    light = blend(color, np.asarray((1.0, 0.99, 0.95), np.float32), 0.45)
    if line is None:
        line = blend(color * np.asarray((0.50, 0.44, 0.58), np.float32), INK, 0.25)
    return {"base": color, "shade": shade, "light": light, "line": line}


class Painter:
    """Premultiplied colour and coverage, painted over in order.

    Each call paints only the window its shape can reach, which is most of the speed.
    """

    def __init__(self, size: int):
        self.grid = Grid(size)
        self.rgb = np.zeros((size, size, 3), np.float32)
        self.alpha = np.zeros((size, size), np.float32)

    def over(self, coverage: np.ndarray, color: np.ndarray, grid: Grid | None = None) -> None:
        """Paint color over the window grid covers (the whole image by default)."""
        window = (grid or self.grid).slices
        coverage = np.clip(coverage, 0.0, 1.0)
        rgb, alpha = self.rgb[window], self.alpha[window]
        rgb *= 1.0 - coverage[..., None]
        rgb += coverage[..., None] * color
        alpha *= 1.0 - coverage
        alpha += coverage

    def mask(self, shape: Shape, soft: float = 0.0, grid: Grid | None = None) -> np.ndarray:
        g = grid or self.grid
        return g.coverage(shape.field(g), soft)

    def fill(self, shape: Shape, color: np.ndarray, clip: Shape | None = None, soft: float = 0.0) -> None:
        g = self.grid.window(shape.bounds, soft + 0.01)
        coverage = self.mask(shape, soft, g)
        if clip is not None:
            coverage *= self.mask(clip, grid=g)
        self.over(coverage, color, g)

    def part(
        self,
        shape: Shape,
        tone: dict[str, np.ndarray],
        *,
        clip: Shape | None = None,
        shade: float = SHADE_OFFSET,
        light: float = LIGHT_OFFSET,
        line: float = LINE_WIDTH,
        color: np.ndarray | None = None,
    ) -> None:
        """A cel-shaded part with its line.

        The shadow is where the part, moved towards the light, no longer covers: its far
        side. The highlight is the same test the other way round, a crescent on the near
        side. [color] may be a whole-image array and then stands in for tone["base"],
        shaded alike.
        """
        g = self.grid.window(shape.bounds, 0.01)
        field = shape.field(g)
        inside = g.coverage(field)
        if clip is not None:
            inside *= self.mask(clip, grid=g)
        base = tone["base"] if color is None else color[g.slices]
        rgb = np.broadcast_to(base, (*g.shape, 3)).copy()
        if shade > 0.0:
            moved = shape.field(g, LIGHT[0] * shade, LIGHT[1] * shade)
            amount = smoothstep(-TONE_SOFTNESS, TONE_SOFTNESS, moved)
            ratio = tone["shade"] / np.maximum(tone["base"], 1e-3)
            rgb = blend(rgb, rgb * ratio, amount)
        if light > 0.0:
            moved = shape.field(g, -LIGHT[0] * light, -LIGHT[1] * light)
            amount = smoothstep(-TONE_SOFTNESS, TONE_SOFTNESS, moved) * smoothstep(-0.02, -0.06, field)
            rgb = blend(rgb, blend(rgb, WHITE, 0.45), amount)
        if line > 0.0:
            band = 1.0 - g.coverage(field + line)
            rgb = blend(rgb, tone["line"], band)
        self.over(inside, rgb, g)

    def cast(self, occluder: Shape, onto: Shape, color: np.ndarray, offset: float = 0.05, strength: float = 1.0) -> None:
        """A soft shadow from one part falling on another below it."""
        g = self.grid.window(onto.bounds, 0.01)
        fall = g.coverage(occluder.field(g, -LIGHT[0] * offset, -LIGHT[1] * offset), 0.03)
        self.over(fall * g.coverage(onto.field(g)) * strength, color, g)


def eye(
    p: Painter,
    cx: float,
    cy: float,
    rx: float,
    ry: float,
    iris: np.ndarray,
    *,
    pupil: float = 0.62,
    tilt: float = 0.0,
    ring: bool = False,
) -> None:
    """The family's eye: a dark oval, a coloured iris welling up from below, two catchlights.

    A [ring] eye shows the whole iris round a dark pupil instead, for a bird.
    """
    outer = ellipse(cx, cy, rx, ry, tilt)
    p.fill(outer, INK)
    g = p.grid.window(outer.bounds, 0.01)
    if ring:
        p.part(ellipse(cx, cy, rx * 0.84, ry * 0.84, tilt), tones(iris), line=0.0, shade=rx * 0.25, light=0.0)
        p.fill(ellipse(cx, cy + ry * 0.04, rx * pupil, ry * pupil, tilt), INK)
    else:
        glow_shape = ellipse(cx, cy + ry * 0.28, rx * 0.78, ry * 0.62, tilt)
        glow = g.coverage(glow_shape.field(g), rx * 0.55) * p.mask(outer, grid=g)
        p.over(glow * 0.85, iris, g)
        core = ellipse(cx, cy + ry * 0.05, rx * pupil, ry * pupil, tilt)
        p.over(p.mask(core, rx * 0.2, g) * 0.75, INK * 0.6, g)
    # Catchlights: a big one up and to the light, a small one opposite.
    p.fill(ellipse(cx - rx * 0.30, cy - ry * 0.36, rx * 0.36, ry * 0.30, -0.4), WHITE)
    p.fill(circle(cx + rx * 0.34, cy + ry * 0.38, min(rx, ry) * 0.15), WHITE)


def blush(p: Painter, cx: float, cy: float, rx: float, ry: float, color: np.ndarray, clip: Shape) -> None:
    spot = ellipse(cx, cy, rx, ry)
    g = p.grid.window(spot.bounds, rx * 0.7)
    p.over(g.coverage(spot.field(g), rx * 0.7) * p.mask(clip, grid=g) * 0.75, color, g)


def finish(p: Painter, silhouette: Shape, edge: np.ndarray) -> tuple[np.ndarray, np.ndarray]:
    """Run the outline round the whole figure in [edge]; straight colour out.

    It sits inside the silhouette, over each part's own line, so nothing is added
    outside the character: no rim, no halo, no shadow.
    """
    g = p.grid.window(silhouette.bounds, 0.01)
    field = silhouette.field(g)
    band = g.coverage(field) * (1.0 - g.coverage(field + OUTLINE_WIDTH))
    rgb, alpha = p.rgb[g.slices], p.alpha[g.slices]
    # Over what is already painted only, so the alpha keeps the parts' own edges.
    rgb += (edge * alpha[..., None] - rgb) * band[..., None]
    alpha = p.alpha
    return p.rgb / np.maximum(alpha, 1e-5)[..., None], alpha


# --------------------------------------------------------------------------------------------
# Mascots
# --------------------------------------------------------------------------------------------

# A neck for the seated bodies, blended into each one: it rises behind the head so the
# head overlaps the body and the two read as one creature, joined only by the chin line.
NECK = ellipse(0.0, 0.10, 0.17, 0.15)


def unicorn(size: int, colors: Sequence[str]) -> tuple[np.ndarray, np.ndarray]:
    """A white unicorn sitting up: rainbow mane and tail, a golden spiral horn."""
    coat, horn_color, cheek, hoof, *rainbow = (parse_color(c) for c in colors)
    p = Painter(size)
    coat_tone = tones(coat, line=np.asarray((0.55, 0.45, 0.72), np.float32))
    coat_tone["shade"] = np.asarray((0.85, 0.81, 0.96), np.float32)
    hair = [tones(c) for c in rainbow]

    head = circle(0.0, -0.24, 0.40).blend(ellipse(0.0, 0.0, 0.32, 0.22), 0.12)
    muzzle = ellipse(0.0, 0.03, 0.22, 0.14)
    body = ellipse(0.0, 0.42, 0.27, 0.25)
    legs = [capsule(x, 0.42, x, 0.64, 0.072) for x in (-0.115, 0.115)]
    haunches = [ellipse(x, 0.58, 0.14, 0.11) for x in (-0.24, 0.24)]
    ear = ellipse(-0.28, -0.56, 0.085, 0.155, -0.5)
    ear_inner = ellipse(-0.275, -0.55, 0.042, 0.10, -0.5)
    horn = polygon([(-0.08, -0.54), (0.08, -0.54), (0.0, -0.87)]).grow(0.02)

    tail_locks = [
        stroke([(-0.18, 0.58), (-0.60, 0.66), (-0.74, 0.32), (-0.56, 0.12)], 0.12, 0.03, bulge=0.02),
        stroke([(-0.18, 0.52), (-0.50, 0.54), (-0.60, 0.28), (-0.47, 0.14)], 0.11, 0.026, bulge=0.02),
        stroke([(-0.18, 0.46), (-0.40, 0.42), (-0.47, 0.25), (-0.38, 0.16)], 0.095, 0.02, bulge=0.015),
    ]
    mane_locks = [
        stroke([(0.10, -0.60), (0.42, -0.68), (0.64, -0.42), (0.56, -0.14)], 0.12, 0.03),
        stroke([(0.16, -0.52), (0.48, -0.50), (0.64, -0.18), (0.52, 0.06)], 0.11, 0.028),
        stroke([(0.24, -0.42), (0.52, -0.30), (0.58, 0.02), (0.42, 0.20)], 0.10, 0.025),
        stroke([(0.30, -0.28), (0.50, -0.12), (0.48, 0.16), (0.30, 0.30)], 0.085, 0.02),
    ]
    forelock = [
        stroke([(0.02, -0.56), (-0.16, -0.66), (-0.32, -0.52), (-0.27, -0.36)], 0.10, 0.022),
        stroke([(0.04, -0.54), (-0.06, -0.50), (-0.14, -0.42), (-0.12, -0.34)], 0.075, 0.016),
    ]

    silhouette = union(head, body, *legs, *haunches, ear, ear.mirrored(), horn, *tail_locks, *mane_locks, *forelock)

    # Back to front: tail, body, legs, head, mane, horn, forelock.
    for lock, tone in zip(tail_locks, (hair[0], hair[2], hair[4])):
        p.part(lock, tone)
    for haunch in haunches:
        p.part(haunch, coat_tone)
    p.part(body, coat_tone)
    for leg in legs:
        p.part(leg, coat_tone)
        p.part(leg & box(0.0, 0.66, 1.0, 0.055), tones(hoof), shade=0.03, light=0.0)
    p.cast(head, body, coat_tone["shade"], 0.07)
    # One ear stands behind the head; the other comes through the mane, so it is painted after it.
    p.part(ear, coat_tone)
    p.part(ear_inner, tones(cheek), line=0.0, light=0.0)
    p.part(head, coat_tone)
    p.part(muzzle, tones(blend(coat, cheek, 0.30)), line=0.0, shade=0.04, clip=head)
    for side in (-1.0, 1.0):
        p.fill(ellipse(side * 0.075, 0.015, 0.024, 0.017, side * 0.4), coat_tone["line"])
    smile = stroke([(-0.06, 0.095), (-0.03, 0.12), (0.03, 0.12), (0.06, 0.095)], 0.009, 0.009, steps=10)
    p.fill(smile, coat_tone["line"])

    for lock, tone in zip(mane_locks, hair):
        p.part(lock, tone)
    p.part(ear.mirrored(), coat_tone)
    p.part(ear_inner.mirrored(), tones(cheek), line=0.0, light=0.0)

    # The horn's spiral: bands slanting across it, each edged with a groove.
    g = p.grid
    horn_tone = tones(horn_color)
    across = (g.ys[:, None] - 0.42 * g.xs[None, :]) / 0.075
    phase = across - np.floor(across)
    groove = smoothstep(0.62, 0.70, phase) * (1.0 - smoothstep(0.92, 0.99, phase))
    deep = horn_color * np.asarray((0.82, 0.62, 0.40), np.float32)
    horn_rgb = blend(np.broadcast_to(horn_color, p.rgb.shape), deep, groove[..., None])
    p.part(horn, horn_tone, color=horn_rgb, shade=0.035)

    for lock, tone in zip(forelock, (hair[5], hair[4])):
        p.part(lock, tone)

    for side in (-1.0, 1.0):
        eye(p, side * 0.155, -0.20, 0.08, 0.10, hair[5]["base"])
        blush(p, side * 0.27, -0.06, 0.065, 0.04, cheek, head)
        for lift in (0.0, 0.045):
            lash = stroke([(side * 0.215, -0.25 + lift), (side * 0.25, -0.27 + lift), (side * 0.27, -0.29 + lift), (side * 0.285, -0.31 + lift)], 0.012, 0.004, steps=6)
            p.fill(lash, INK)
    return finish(p, silhouette, np.asarray((0.40, 0.30, 0.60), np.float32))


def fox(size: int, colors: Sequence[str]) -> tuple[np.ndarray, np.ndarray]:
    """A red fox sitting up, tail curled round: cream face and chest, dark ear tips and socks."""
    fur, cream, dark, cheek, iris = (parse_color(c) for c in colors)
    p = Painter(size)
    fur_tone = tones(fur)
    cream_tone = tones(cream, line=fur_tone["line"])
    cream_tone["shade"] = blend(cream, fur, 0.28)
    dark_tone = tones(dark)

    tuft = stroke([(-0.16, 0.0), (-0.32, -0.01), (-0.44, 0.03), (-0.52, 0.11)], 0.11, 0.012)
    head = ellipse(0.0, -0.20, 0.40, 0.35).blend(tuft, 0.06).blend(tuft.mirrored(), 0.06).blend(ellipse(0.0, 0.03, 0.2, 0.11), 0.1)
    face = ellipse(-0.18, 0.05, 0.25, 0.14).blend(tuft, 0.05) | ellipse(0.18, 0.05, 0.25, 0.14).blend(tuft.mirrored(), 0.05)
    ear = polygon([(-0.37, -0.36), (-0.10, -0.50), (-0.36, -0.80)]).grow(0.035)
    ear_inner = polygon([(-0.32, -0.42), (-0.18, -0.50), (-0.33, -0.68)]).grow(0.02)
    ear_tip = circle(-0.36, -0.79, 0.15)
    body = ellipse(0.0, 0.42, 0.25, 0.26).blend(NECK, 0.1)
    chest = ellipse(0.0, 0.30, 0.15, 0.22)
    legs = [capsule(x, 0.44, x, 0.66, 0.07) for x in (-0.10, 0.10)]
    haunches = [ellipse(x, 0.58, 0.13, 0.11) for x in (-0.22, 0.22)]
    tail = stroke([(0.10, 0.64), (0.62, 0.76), (0.86, 0.36), (0.64, -0.04)], 0.08, 0.035, bulge=0.12)
    tail_tip = circle(0.64, -0.10, 0.20)

    silhouette = union(head, ear, ear.mirrored(), body, *legs, *haunches, tail)

    p.part(tail, fur_tone)
    p.part(tail_tip, cream_tone, clip=tail.grow(-LINE_WIDTH))
    for haunch in haunches:
        p.part(haunch, fur_tone)
    p.part(body, fur_tone)
    p.part(chest, cream_tone, clip=body, line=0.0, shade=0.04)
    for leg in legs:
        p.part(leg, fur_tone)
        p.part(leg & box(0.0, 0.64, 1.0, 0.09), dark_tone, shade=0.03, light=0.0)
    p.cast(head, body, fur_tone["shade"], 0.07)
    for side in (ear, ear.mirrored()):
        p.part(side, fur_tone)
    for side, tip in ((ear, ear_tip), (ear.mirrored(), ear_tip.mirrored())):
        p.part(side & tip, dark_tone, line=0.0)
    for side in (ear_inner, ear_inner.mirrored()):
        p.part(side, cream_tone, line=0.0, light=0.0)
    p.part(head, fur_tone)
    p.part(face, cream_tone, clip=head.grow(-LINE_WIDTH), line=0.0, shade=0.04)
    nose = ellipse(0.0, 0.0, 0.055, 0.035).blend(circle(0.0, 0.03, 0.02), 0.03)
    p.part(nose, dark_tone, line=0.0, shade=0.02, light=0.012)
    mouth = stroke([(-0.06, 0.07), (-0.03, 0.095), (-0.005, 0.085), (0.0, 0.06)], 0.009, 0.009, steps=8)
    p.fill(mouth | mouth.mirrored(), dark_tone["base"])

    for side in (-1.0, 1.0):
        eye(p, side * 0.155, -0.18, 0.075, 0.095, iris)
        blush(p, side * 0.26, -0.04, 0.06, 0.035, cheek, head)
    return finish(p, silhouette, fur_tone["line"])


def owl(size: int, colors: Sequence[str]) -> tuple[np.ndarray, np.ndarray]:
    """A round snowy owl: a speckled egg of a body, a pale face, big golden eyes."""
    plumage, gold, speckle, cheek, beak_color = (parse_color(c) for c in colors)
    p = Painter(size)
    feather = tones(plumage, line=blend(speckle, INK, 0.45))
    feather["shade"] = blend(plumage, speckle, 0.35)
    wing_tone = dict(feather, base=blend(plumage, speckle, 0.12))
    wing_tone["shade"] = blend(plumage, speckle, 0.5)
    beak_tone = tones(beak_color)

    body = ellipse(0.0, 0.02, 0.56, 0.62).blend(ellipse(0.0, -0.36, 0.50, 0.32), 0.1)
    tuft = stroke([(0.0, -0.62), (-0.02, -0.70), (-0.07, -0.76), (-0.13, -0.77)], 0.05, 0.016, steps=10)
    wing = ellipse(-0.50, 0.16, 0.17, 0.36, 0.28)
    disc = circle(-0.20, -0.22, 0.24)
    feet = [union(*(ellipse(x + dx, 0.64, 0.04, 0.05) for dx in (-0.055, 0.0, 0.055))) for x in (-0.17, 0.17)]
    beak = polygon([(-0.06, -0.12), (0.06, -0.12), (0.0, 0.0)]).grow(0.02)

    silhouette = union(body, tuft, tuft.mirrored(), wing, wing.mirrored(), *feet)

    for side in (tuft, tuft.mirrored()):
        p.part(side, feather)
    p.part(body, feather)
    # Chevrons on the breast and the crown, the speckling a snowy owl carries.
    marks = []
    for y, count in ((0.18, 3), (0.32, 4), (0.46, 3), (-0.56, 2)):
        for i in range(count):
            x = (i - (count - 1) / 2.0) * 0.17
            arm = 0.04
            marks.append(capsule(x - arm, y - 0.02, x, y + 0.01, 0.014) | capsule(x, y + 0.01, x + arm, y - 0.02, 0.014))
    chevrons = union(*marks)
    p.fill(chevrons, blend(plumage, speckle, 0.75), clip=body.grow(-0.03))
    for side in (wing, wing.mirrored()):
        p.part(side, wing_tone)
        spots = union(*(ellipse(x, y, 0.045, 0.022, -0.3) for x, y in ((-0.52, 0.02), (-0.44, 0.14), (-0.56, 0.22), (-0.47, 0.32), (-0.54, 0.40))))
        p.fill(spots if side is wing else spots.mirrored(), blend(plumage, speckle, 0.7), clip=side.grow(-0.03))
    for foot, x in zip(feet, (-0.17, 0.17)):
        p.part(foot, feather, shade=0.025, light=0.0)
        claws = union(*(circle(x + dx, 0.70, 0.035) for dx in (-0.055, 0.0, 0.055)))
        p.fill(foot & claws, beak_tone["base"])

    face = disc | disc.mirrored()
    p.part(face, tones(WHITE, line=feather["line"]), shade=0.03, light=0.0, line=0.009)
    for side in (-1.0, 1.0):
        eye(p, side * 0.20, -0.22, 0.155, 0.155, gold, ring=True, pupil=0.48)
        blush(p, side * 0.36, -0.04, 0.07, 0.04, cheek, body)
    p.part(beak, beak_tone, shade=0.025, light=0.015, line=0.0)
    return finish(p, silhouette, blend(speckle, INK, 0.65))


def robot(size: int, colors: Sequence[str]) -> tuple[np.ndarray, np.ndarray]:
    """A small friendly robot: a rounded shell, a screen for a face, an antenna with a glowing tip."""
    paint, shell, screen_color, glow, cheek, bulb = (parse_color(c) for c in colors)
    p = Painter(size)
    g = p.grid
    paint_tone = tones(paint)
    shell_tone = tones(shell, line=paint_tone["line"])
    screen_tone = tones(screen_color, line=paint_tone["line"])
    bulb_tone = tones(bulb)

    head = box(0.0, -0.20, 0.42, 0.32, 0.17)
    screen = box(0.0, -0.18, 0.32, 0.22, 0.12)
    ear = circle(-0.44, -0.20, 0.085)
    ear_cap = circle(-0.44, -0.20, 0.04)
    stalk = capsule(0.0, -0.50, 0.0, -0.70, 0.022)
    socket = ellipse(0.0, -0.52, 0.09, 0.05)
    tip = circle(0.0, -0.75, 0.07)
    neck = box(0.0, 0.15, 0.10, 0.06, 0.03)
    body = box(0.0, 0.38, 0.27, 0.21, 0.12)
    panel = box(0.0, 0.36, 0.15, 0.10, 0.05)
    arm = capsule(-0.27, 0.28, -0.40, 0.44, 0.06)
    hand = circle(-0.41, 0.48, 0.075)
    leg = capsule(-0.12, 0.55, -0.12, 0.64, 0.065)
    foot = box(-0.13, 0.69, 0.11, 0.05, 0.05)

    sides = [arm, hand, leg, foot]
    silhouette = union(head, ear, ear.mirrored(), stalk, socket, tip, neck, body, *sides, *(s.mirrored() for s in sides))

    for part in (leg, leg.mirrored()):
        p.part(part, shell_tone)
    for part in (foot, foot.mirrored()):
        p.part(part, paint_tone)
    for part in (arm, arm.mirrored()):
        p.part(part, shell_tone)
    p.part(neck, shell_tone)
    p.part(body, paint_tone)
    p.part(panel, shell_tone, shade=0.03)
    heart = circle(-0.03, 0.34, 0.035).blend(circle(0.03, 0.34, 0.035), 0.01) | polygon([(-0.062, 0.355), (0.062, 0.355), (0.0, 0.42)])
    p.part(heart, tones(cheek), line=0.0, shade=0.015, light=0.01)
    for part in (hand, hand.mirrored()):
        p.part(part, shell_tone)
    p.cast(head, body, paint_tone["shade"], 0.07)

    p.part(stalk, shell_tone, light=0.0, shade=0.015)
    p.part(socket, paint_tone, shade=0.03)
    p.part(tip, bulb_tone, shade=0.03)
    # The glow stays inside the bulb: a hot core rather than a halo round it.
    p.fill(circle(0.0, -0.75, 0.04), blend(bulb, WHITE, 0.6), clip=tip, soft=0.03)
    p.fill(circle(-0.022, -0.775, 0.02), WHITE)
    for part, cap in ((ear, ear_cap), (ear.mirrored(), ear_cap.mirrored())):
        p.part(part, paint_tone, shade=0.04)
        p.part(cap, shell_tone, shade=0.02, line=0.0)
    p.part(head, shell_tone)
    p.part(screen, screen_tone, shade=0.0, light=0.0, line=0.012)

    # The face is light on a dark screen: glowing eyes, a smile, blush.
    face = screen.grow(-0.012)
    for side in (-1.0, 1.0):
        socket_eye = ellipse(side * 0.14, -0.20, 0.07, 0.09)
        p.over(g.coverage(socket_eye.field(g), 0.08) * p.mask(face) * 0.45, glow)
        p.fill(socket_eye, glow)
        p.fill(ellipse(side * 0.14, -0.17, 0.05, 0.05), blend(glow, WHITE, 0.55), soft=0.03)
        p.fill(ellipse(side * 0.14 - 0.022, -0.235, 0.024, 0.02, -0.4), WHITE)
        p.fill(circle(side * 0.14 + 0.025, -0.165, 0.011), WHITE)
        blush(p, side * 0.235, -0.07, 0.05, 0.03, cheek, face)
    smile = stroke([(-0.07, -0.07), (-0.04, -0.03), (0.04, -0.03), (0.07, -0.07)], 0.014, 0.014, steps=10)
    p.over(g.coverage(smile.field(g), 0.05) * 0.4, glow)
    p.fill(smile, glow)
    # A sheen across the glass.
    glare = box(-0.20, -0.335, 0.11, 0.016, 0.016, -0.42) | circle(-0.05, -0.37, 0.016)
    p.over(p.mask(glare) * p.mask(face) * 0.6, WHITE)
    return finish(p, silhouette, paint_tone["line"])


def cat(size: int, colors: Sequence[str]) -> tuple[np.ndarray, np.ndarray]:
    """A ginger kitten sitting up: tabby stripes, white socks, a striped tail held high."""
    coat, cream, stripe, pink, iris = (parse_color(c) for c in colors)
    p = Painter(size)
    coat_tone = tones(coat)
    cream_tone = tones(cream, line=coat_tone["line"])
    cream_tone["shade"] = blend(cream, coat, 0.3)

    head = ellipse(0.0, -0.18, 0.43, 0.33).blend(ellipse(0.0, -0.02, 0.30, 0.18), 0.1)
    ear = polygon([(-0.40, -0.26), (-0.13, -0.44), (-0.35, -0.62)]).grow(0.05)
    ear_inner = polygon([(-0.34, -0.33), (-0.20, -0.43), (-0.33, -0.54)]).grow(0.025)
    muzzle = circle(-0.065, 0.0, 0.085) | circle(0.065, 0.0, 0.085)
    body = ellipse(0.0, 0.42, 0.26, 0.25).blend(NECK, 0.1)
    belly = ellipse(0.0, 0.40, 0.14, 0.19)
    legs = [capsule(x, 0.44, x, 0.66, 0.068) for x in (-0.10, 0.10)]
    haunches = [ellipse(x, 0.58, 0.13, 0.11) for x in (-0.22, 0.22)]
    tail_path = [(-0.18, 0.62), (-0.60, 0.66), (-0.66, 0.30), (-0.52, 0.02)]
    tail = stroke(tail_path, 0.06, 0.055)

    silhouette = union(head, ear, ear.mirrored(), body, *legs, *haunches, tail)

    p.part(tail, coat_tone)
    path = _bezier(tail_path, 8)
    bands = []
    for i in (3, 5, 7):
        (ax, ay), (bx, by) = path[i - 1], path[i]
        nx, ny = -(by - ay), bx - ax
        norm = math.hypot(nx, ny)
        nx, ny = nx / norm * 0.08, ny / norm * 0.08
        bands.append(capsule(bx - nx, by - ny, bx + nx, by + ny, 0.018))
    p.fill(union(*bands), stripe, clip=tail.grow(-LINE_WIDTH))
    for haunch in haunches:
        p.part(haunch, coat_tone)
    p.part(body, coat_tone)
    p.part(belly, cream_tone, clip=body, line=0.0, shade=0.04)
    for leg in legs:
        p.part(leg, coat_tone)
        paw = leg & box(0.0, 0.65, 1.0, 0.07)
        p.part(paw, cream_tone, shade=0.03, light=0.0, line=0.0, clip=leg.grow(-LINE_WIDTH))
    p.cast(head, body, coat_tone["shade"], 0.07)
    for side in (ear, ear.mirrored()):
        p.part(side, coat_tone)
    for side in (ear_inner, ear_inner.mirrored()):
        p.part(side, tones(pink), line=0.0, light=0.0)
    p.part(head, coat_tone)
    # Tabby marks: three on the brow, two on each cheek.
    marks = [stroke([(x, -0.50), (x, -0.46), (x * 0.9, -0.42), (x * 0.8, -0.38)], 0.026, 0.008, steps=8) for x in (-0.09, 0.0, 0.09)]
    for y in (-0.16, -0.08):
        cheek_mark = stroke([(-0.44, y), (-0.40, y), (-0.36, y + 0.005), (-0.32, y + 0.01)], 0.022, 0.006, steps=8)
        marks += [cheek_mark, cheek_mark.mirrored()]
    p.fill(union(*marks), stripe, clip=head.grow(-LINE_WIDTH))
    p.part(muzzle, cream_tone, clip=head, line=0.0, shade=0.03)
    nose = polygon([(-0.045, -0.06), (0.045, -0.06), (0.0, -0.015)]).grow(0.012)
    p.part(nose, tones(pink), line=0.0, shade=0.015, light=0.01)
    mouth = stroke([(0.0, -0.01), (-0.005, 0.03), (-0.035, 0.05), (-0.06, 0.03)], 0.008, 0.008, steps=8)
    p.fill(mouth | mouth.mirrored(), coat_tone["line"])
    whiskers = []
    for dy, lean in ((-0.02, -0.03), (0.03, 0.0)):
        whisker = stroke([(-0.18, dy), (-0.25, dy + lean * 0.5), (-0.31, dy + lean), (-0.36, dy + lean * 1.4)], 0.006, 0.004, steps=8)
        whiskers += [whisker, whisker.mirrored()]
    p.fill(union(*whiskers), coat_tone["line"])

    for side in (-1.0, 1.0):
        eye(p, side * 0.17, -0.18, 0.085, 0.10, iris)
        blush(p, side * 0.27, -0.03, 0.06, 0.035, pink, head)
    return finish(p, silhouette, coat_tone["line"])


def panda(size: int, colors: Sequence[str]) -> tuple[np.ndarray, np.ndarray]:
    """A round panda cub hugging a sprig of bamboo."""
    fur, black, cheek, bamboo, iris = (parse_color(c) for c in colors)
    p = Painter(size)
    line = blend(black, INK, 0.5)
    fur_tone = tones(fur, line=line)
    fur_tone["shade"] = blend(fur, np.asarray((0.62, 0.62, 0.78), np.float32), 0.35)
    black_tone = tones(black, line=line)
    black_tone["shade"] = black * 0.62
    bamboo_tone = tones(bamboo)

    head = ellipse(0.0, -0.20, 0.46, 0.37)
    ear = circle(-0.35, -0.50, 0.13)
    patch = ellipse(-0.18, -0.17, 0.115, 0.15, 0.55)
    muzzle = ellipse(0.0, 0.02, 0.15, 0.10)
    # No neck: the body rises right under the chin, so the head sits low and heavy on it.
    body = ellipse(0.0, 0.37, 0.31, 0.29)
    # The shoulder saddle: black from under the chin over the shoulders into the arms,
    # leaving a small white chest.
    band = ellipse(0.0, 0.18, 0.40, 0.17) - ellipse(0.0, 0.40, 0.12, 0.15)
    leg = ellipse(-0.21, 0.62, 0.13, 0.10)
    pad = ellipse(-0.21, 0.635, 0.06, 0.045)
    arm = capsule(-0.26, 0.30, -0.19, 0.47, 0.08)
    hold = capsule(0.26, 0.30, 0.29, 0.42, 0.08)
    stalk = capsule(0.27, 0.66, 0.40, -0.04, 0.042)
    leaf = ellipse(0.52, -0.06, 0.12, 0.04, -0.5)
    leaf_low = ellipse(0.50, 0.08, 0.11, 0.035, 0.45)

    silhouette = union(head, ear, ear.mirrored(), body, leg, leg.mirrored(), arm, hold, stalk, leaf, leaf_low)

    for side in (ear, ear.mirrored()):
        p.part(side, black_tone)
    p.part(body, fur_tone)
    # The head's shadow falls on the white chest; the saddle over it stays black.
    p.cast(head, body, fur_tone["shade"], 0.07)
    p.part(band, black_tone, clip=body.grow(-LINE_WIDTH), line=0.0)
    p.part(stalk, bamboo_tone)
    p.fill(union(*(box(0.0, y, 1.0, 0.008) for y in (0.50, 0.24, 0.04))), bamboo_tone["line"], clip=stalk)
    for blade in (leaf, leaf_low):
        p.part(blade, bamboo_tone, shade=0.025)
    for side in (leg, leg.mirrored()):
        p.part(side, black_tone)
    for side in (pad, pad.mirrored()):
        p.part(side, tones(cheek), line=0.0, light=0.0, shade=0.02)
    # One paw rests on the knee, the other closes round the stalk.
    for side in (arm, hold):
        p.part(side, black_tone)
    p.part(head, fur_tone)
    for side in (patch, patch.mirrored()):
        p.part(side, black_tone, line=0.0, light=0.0, shade=0.03)
    p.part(muzzle, tones(blend(fur, cheek, 0.12)), line=0.0, shade=0.03)
    nose = ellipse(0.0, -0.035, 0.05, 0.032)
    p.part(nose, black_tone, line=0.0, shade=0.015, light=0.01)
    mouth = stroke([(0.0, -0.01), (-0.005, 0.025), (-0.03, 0.045), (-0.055, 0.03)], 0.008, 0.008, steps=8)
    p.fill(mouth | mouth.mirrored(), line)

    for side in (-1.0, 1.0):
        eye(p, side * 0.175, -0.19, 0.06, 0.075, iris)
        blush(p, side * 0.30, -0.02, 0.06, 0.035, cheek, head)
    return finish(p, silhouette, DUSK)


def penguin(size: int, colors: Sequence[str]) -> tuple[np.ndarray, np.ndarray]:
    """An emperor chick: grey down, a dark cap round a white face, a striped scarf."""
    down, cap, face_color, scarf_color, feet_color = (parse_color(c) for c in colors)
    p = Painter(size)
    line = blend(cap, INK, 0.5)
    down_tone = tones(down, line=line)
    cap_tone = tones(cap, line=line)
    cap_tone["shade"] = cap * 0.62
    face_tone = tones(face_color, line=line)
    face_tone["shade"] = blend(face_color, down, 0.6)
    scarf_tone = tones(scarf_color)
    feet_tone = tones(feet_color)

    body = ellipse(0.0, 0.08, 0.44, 0.60).blend(ellipse(0.0, -0.30, 0.40, 0.34), 0.12)
    hood = ellipse(0.0, -0.30, 0.42, 0.36)
    face = ellipse(-0.15, -0.18, 0.17, 0.19).blend(ellipse(0.15, -0.18, 0.17, 0.19), 0.06)
    belly = ellipse(0.0, 0.40, 0.28, 0.27)
    flipper = ellipse(-0.43, 0.24, 0.085, 0.22, 0.45)
    foot = ellipse(-0.14, 0.67, 0.11, 0.05)
    beak = polygon([(-0.05, -0.125), (0.05, -0.125), (0.0, -0.045)]).grow(0.018)
    scarf_path = [(-0.50, 0.0), (-0.22, 0.13), (0.22, 0.13), (0.50, 0.0)]
    wrap = stroke(scarf_path, 0.065, 0.065) & body.grow(0.03)
    tail_path = [(0.15, 0.12), (0.18, 0.22), (0.20, 0.30), (0.23, 0.38)]
    tail_end = stroke(tail_path, 0.06, 0.055)
    scarf = wrap | tail_end

    silhouette = union(body, flipper, flipper.mirrored(), foot, foot.mirrored(), scarf)

    for side in (foot, foot.mirrored()):
        p.part(side, feet_tone, shade=0.025)
    for side in (flipper, flipper.mirrored()):
        p.part(side, cap_tone)
    p.part(body, down_tone)
    p.part(belly, tones(blend(down, face_color, 0.6)), clip=body, line=0.0, shade=0.04)
    p.part(hood, cap_tone, clip=body.grow(-LINE_WIDTH), line=0.0)
    p.part(face, face_tone, line=0.0, shade=0.035)
    fringe = union(*(capsule(0.23 + dx, 0.42, 0.235 + dx * 1.3, 0.47, 0.012) for dx in (-0.04, 0.0, 0.04)))
    p.fill(fringe, scarf_tone["shade"])
    p.part(tail_end, scarf_tone)
    stripe_color = blend(scarf_color, WHITE, 0.75)
    p.fill(union(*(box(0.20, y, 1.0, 0.014, 0.0, -0.12) for y in (0.23, 0.31))), stripe_color, clip=tail_end.grow(-0.012))
    p.part(wrap, scarf_tone)
    p.fill(stroke(scarf_path, 0.013, 0.013), stripe_color, clip=wrap.grow(-0.012))
    p.part(beak, feet_tone, shade=0.025, light=0.012)

    for side in (-1.0, 1.0):
        eye(p, side * 0.15, -0.20, 0.07, 0.085, cap * 2.2)
        blush(p, side * 0.22, -0.08, 0.05, 0.03, scarf_color, face)
    return finish(p, silhouette, DUSK)


def dragon(size: int, colors: Sequence[str]) -> tuple[np.ndarray, np.ndarray]:
    """A baby dragon sitting up: little wings, cream horns and spines, a scaled belly."""
    scales, belly_color, wing_color, horn_color, cheek, iris = (parse_color(c) for c in colors)
    p = Painter(size)
    scale_tone = tones(scales)
    belly_tone = tones(belly_color, line=scale_tone["line"])
    belly_tone["shade"] = blend(belly_color, scales, 0.3)
    wing_tone = tones(wing_color, line=scale_tone["line"])
    horn_tone = tones(horn_color, line=scale_tone["line"])

    head = ellipse(0.0, -0.22, 0.38, 0.32).blend(ellipse(0.0, -0.02, 0.26, 0.16), 0.1)
    snout = ellipse(0.0, 0.0, 0.20, 0.11)
    horn = stroke([(-0.18, -0.46), (-0.24, -0.58), (-0.32, -0.66), (-0.40, -0.70)], 0.055, 0.012, steps=16)
    frill = polygon([(-0.34, -0.30), (-0.52, -0.40), (-0.42, -0.18)]).grow(0.02)
    spines = union(*(polygon([(x - 0.055, -0.48), (x + 0.055, -0.48), (x, -0.64 + abs(x) * 0.5)]).grow(0.015) for x in (-0.11, 0.0, 0.11)))
    wing = (polygon([(-0.18, 0.34), (-0.30, 0.08), (-0.56, -0.06), (-0.68, 0.10), (-0.62, 0.32), (-0.40, 0.40)]).grow(0.02)
            - circle(-0.69, 0.30, 0.08) - circle(-0.52, 0.43, 0.08))
    body = ellipse(0.0, 0.43, 0.26, 0.25).blend(NECK, 0.1)
    belly = ellipse(0.0, 0.42, 0.15, 0.20)
    legs = [capsule(x, 0.45, x, 0.66, 0.068) for x in (-0.10, 0.10)]
    haunches = [ellipse(x, 0.59, 0.13, 0.11) for x in (-0.22, 0.22)]
    tail = stroke([(0.18, 0.62), (0.56, 0.76), (0.76, 0.64), (0.79, 0.50)], 0.07, 0.025)
    spade = polygon([(0.72, 0.52), (0.79, 0.50), (0.86, 0.52), (0.79, 0.36)]).grow(0.03)

    silhouette = union(head, horn, horn.mirrored(), frill, frill.mirrored(), spines, wing, wing.mirrored(), body, *legs, *haunches, tail, spade)

    for side in (wing, wing.mirrored()):
        p.part(side, wing_tone)
        bones = union(*(capsule(-0.54, -0.03, x, y, 0.012) for x, y in ((-0.62, 0.22), (-0.46, 0.33))))
        p.fill(bones if side is wing else bones.mirrored(), scale_tone["base"], clip=side)
    p.part(tail, scale_tone)
    p.part(spade, scale_tone)
    for haunch in haunches:
        p.part(haunch, scale_tone)
    p.part(body, scale_tone)
    p.part(belly, belly_tone, clip=body, line=0.0, shade=0.04)
    rows = union(*(stroke([(-0.14, y), (-0.05, y + 0.03), (0.05, y + 0.03), (0.14, y)], 0.006, 0.006, steps=10) for y in (0.30, 0.40, 0.50)))
    p.fill(rows, belly_tone["shade"], clip=belly)
    for leg in legs:
        p.part(leg, scale_tone)
        claws = union(*(circle(leg.bounds[0] + 0.068 + dx, 0.71, 0.02) for dx in (-0.035, 0.0, 0.035)))
        p.fill(claws, horn_color, clip=leg.grow(-LINE_WIDTH))
    p.cast(head, body, scale_tone["shade"], 0.07)
    for part in (horn, horn.mirrored()):
        p.part(part, horn_tone, shade=0.03)
    for part in (frill, frill.mirrored()):
        p.part(part, wing_tone, shade=0.03)
    p.part(spines, horn_tone, shade=0.02)
    p.part(head, scale_tone)
    p.part(snout, tones(blend(scales, belly_color, 0.35)), clip=head, line=0.0, shade=0.035)
    for side in (-1.0, 1.0):
        p.fill(ellipse(side * 0.06, -0.02, 0.018, 0.012, side * 0.4), scale_tone["line"])
    smile = stroke([(-0.08, 0.05), (-0.04, 0.08), (0.04, 0.08), (0.08, 0.05)], 0.009, 0.009, steps=10)
    p.fill(smile, scale_tone["line"])

    for side in (-1.0, 1.0):
        eye(p, side * 0.16, -0.22, 0.08, 0.10, iris)
        blush(p, side * 0.26, -0.08, 0.06, 0.035, cheek, head)
    return finish(p, silhouette, scale_tone["line"])


MASCOTS: dict[str, Callable[[int, Sequence[str]], tuple[np.ndarray, np.ndarray]]] = {
    "unicorn": unicorn,
    "fox": fox,
    "owl": owl,
    "robot": robot,
    "cat": cat,
    "panda": panda,
    "penguin": penguin,
    "dragon": dragon,
}
