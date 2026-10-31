from dataclasses import dataclass
import math
from pathlib import Path

import numpy as np
import shapely
from shapely.geometry import Polygon
import trimesh


@dataclass(frozen=True)
class Icon:
    sphere_radius: float = 108.0
    pixel_radius: float = 340.0
    antenna_radius: float = 4.4
    antenna_length: float = 0.65 * 108.0
    eye_radius: float = 40 * 108.0 / 440
    mouth_ratio: float = 1.35


def model(icon):
    sphere = trimesh.creation.icosphere(subdivisions=5, radius=icon.sphere_radius)
    cutters = []
    for x, y, radius in (
        (-0.115, 0.42, icon.eye_radius),
        (0.115, 0.42, icon.eye_radius),
        (0, -0.20, icon.eye_radius * icon.mouth_ratio),
    ):
        arc = math.hypot(x, y)
        axis = np.array(
            [x * math.sin(arc) / arc, y * math.sin(arc) / arc, math.cos(arc)]
        )
        cutter = trimesh.creation.cylinder(
            radius=radius, height=icon.sphere_radius * 3, sections=128
        )
        cutter.apply_transform(trimesh.geometry.align_vectors([0, 0, 1], axis))
        cutters.append(cutter)
    drilled = trimesh.boolean.difference([sphere, *cutters], engine="manifold")
    radial = drilled.triangles_center / np.linalg.norm(
        drilled.triangles_center, axis=1
    )[:, None]
    exterior = np.einsum("ij,ij->i", drilled.face_normals, radial) > 0.98
    meshes = [drilled.submesh([np.flatnonzero(exterior)], append=True)]
    for side in (-1, 1):
        start = icon.sphere_radius * np.array([side * 0.25, 0.75, 0.20])
        axis = np.array(
            [side * math.sin(math.radians(30)), math.cos(math.radians(30)), 0]
        )
        end = start + icon.antenna_length * axis
        cylinder = trimesh.creation.cylinder(
            radius=icon.antenna_radius, segment=[start, end], sections=64
        )
        caps = []
        for position in (start, end):
            cap = trimesh.creation.icosphere(
                subdivisions=3, radius=icon.antenna_radius
            )
            cap.apply_translation(position)
            caps.append(cap)
        meshes.append(trimesh.boolean.union([cylinder, *caps], engine="manifold"))
    for mesh in meshes:
        mesh.vertices = mesh.vertices.astype(np.float32).astype(np.float64)
    return meshes


def perspective(meshes, icon):
    normal = np.array(
        [
            math.sin(math.pi / 6) * 0.5,
            math.sin(math.pi / 6) * math.sqrt(3) / 2,
            math.cos(math.pi / 6),
        ]
    )
    right = np.array([math.sqrt(3) / 2, -0.5, 0])
    rotation = np.column_stack([right, np.cross(normal, right), normal])
    distance = icon.sphere_radius * 4
    focal_length = (
        icon.pixel_radius
        * math.sqrt(distance**2 - icon.sphere_radius**2)
        / icon.sphere_radius
    )
    polygons = []
    for mesh in meshes:
        vertices = mesh.vertices @ rotation.T
        normals = mesh.face_normals @ rotation.T
        centers = mesh.triangles_center @ rotation.T
        facing = np.einsum(
            "ij,ij->i", normals, np.array([0, 0, distance]) - centers
        ) > 0
        projected = vertices[:, :2] * (
            focal_length / (distance - vertices[:, 2])
        )[:, None]
        projected = projected * np.array([1, -1]) + np.array([0, 512])
        for face in mesh.faces[facing]:
            triangle = Polygon(projected[face])
            if triangle.area > 1e-9:
                polygons.append(triangle)
    silhouette = shapely.union_all(polygons).simplify(
        0.025, preserve_topology=True
    )
    polygons = (
        list(silhouette.geoms) if hasattr(silhouette, "geoms") else [silhouette]
    )
    polygons = [
        Polygon(
            polygon.exterior,
            [ring for ring in polygon.interiors if Polygon(ring).area > 1e-6],
        )
        for polygon in polygons
        if polygon.area > 1e-6
    ]
    paths = []
    for polygon in polygons:
        for ring in [polygon.exterior, *polygon.interiors]:
            paths.append(
                "M"
                + " L".join(f"{x:.4f},{y:.4f}" for x, y in ring.coords)
                + " Z"
            )
    return " ".join(paths)


def main():
    directory = Path(__file__).resolve().parent
    resources = directory.parents[1] / "androidApp/src/main/res/drawable"
    icon = Icon()
    path = perspective(model(icon), icon)
    svg = (
        '<svg xmlns="http://www.w3.org/2000/svg" width="512" height="512" '
        'viewBox="0 0 512 512"><title>Perspective Android ball projection</title>'
        '<defs><clipPath id="perspective-icon"><rect width="512" height="512" '
        'rx="112"/></clipPath></defs>'
        f'<path d="{path}" fill="#3DDC84" fill-rule="evenodd" '
        'clip-path="url(#perspective-icon)"/></svg>'
    )
    foreground = f'''<?xml version="1.0" encoding="utf-8"?>
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="108dp"
    android:height="108dp"
    android:viewportWidth="768"
    android:viewportHeight="768">
    <group android:translateX="128" android:translateY="128">
        <clip-path android:pathData="M112,0H400A112,112 0,0 1,512 112V400A112,112 0,0 1,400 512H112A112,112 0,0 1,0 400V112A112,112 0,0 1,112 0Z" />
        <path
            android:fillColor="#3DDC84"
            android:fillType="evenOdd"
            android:pathData="{path}" />
    </group>
</vector>
'''
    background = '''<?xml version="1.0" encoding="utf-8"?>
<color xmlns:android="http://schemas.android.com/apk/res/android">#00000000</color>
'''
    (directory / "icon.svg").write_text(svg, encoding="ascii")
    (resources / "ic_launcher_foreground.xml").write_text(
        foreground, encoding="ascii"
    )
    (resources / "ic_launcher_background.xml").write_text(
        background, encoding="ascii"
    )


if __name__ == "__main__":
    main()
