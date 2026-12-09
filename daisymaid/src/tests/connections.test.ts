import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import test from "node:test";
import {
  createConnectionPaths,
  createRoundedPath,
  flattenPath,
  type Connection,
  type ConnectionPath
} from "../connections.js";
import { extractDaisymaidBlock, layoutDiagram, parseDaisymaid, routeDiagram, type Point } from "../index.js";

function connection(points: readonly Point[]): Connection {
  return { points, style: "solid", startArrow: "none", endArrow: "none" };
}

function intersections(a: readonly Point[], b: readonly Point[]): Point[] {
  const found: Point[] = [];
  for (let i = 1; i < a.length; i++) {
    const p = a[i - 1];
    const q = a[i];
    if (!p || !q) {
      continue;
    }
    for (let j = 1; j < b.length; j++) {
      const r = b[j - 1];
      const s = b[j];
      if (!r || !s) {
        continue;
      }
      const dx = q.x - p.x;
      const dy = q.y - p.y;
      const ex = s.x - r.x;
      const ey = s.y - r.y;
      const determinant = dx * ey - dy * ex;
      if (Math.abs(determinant) < 1e-8) {
        continue;
      }
      const t = ((r.x - p.x) * ey - (r.y - p.y) * ex) / determinant;
      const u = ((r.x - p.x) * dy - (r.y - p.y) * dx) / determinant;
      if (t >= -1e-8 && t <= 1 + 1e-8 && u >= -1e-8 && u <= 1 + 1e-8) {
        const point = { x: p.x + t * dx, y: p.y + t * dy };
        if (!found.some((other) => Math.hypot(point.x - other.x, point.y - other.y) < 0.01)) {
          found.push(point);
        }
      }
    }
  }
  return found;
}

function gapCovers(path: ConnectionPath, point: Point): boolean {
  return path.gaps.some((gap) => Math.hypot(point.x - gap.x, point.y - gap.y) < gap.radius - 1);
}

test("rounded corners have tangent-aligned cubic curves with a circular radius", () => {
  const path = createRoundedPath(connection([{ x: 0, y: 0 }, { x: 0, y: 40 }, { x: 60, y: 40 }]), 12);
  const curve = path.find((command) => command.kind === "curve");
  assert.ok(curve?.kind === "curve");
  assert.equal(curve.control1.x, 0);
  assert.ok(curve.control1.y > 28);
  assert.equal(curve.control2.y, 40);
  assert.ok(curve.control2.x < 12);
  assert.ok(Math.abs(curve.point.x - 12) < 1e-8);
  assert.equal(curve.point.y, 40);
  const curvePoints = flattenPath(path).filter((point) => point.y > 28 && point.x < 12);
  assert.ok(curvePoints.length >= 8);
  for (const point of curvePoints) {
    assert.ok(Math.abs(Math.hypot(point.x - 12, point.y - 28) - 12) < 0.01);
  }
});

test("short segments limit corner radii and zero radius keeps square corners", () => {
  const edge = connection([{ x: 0, y: 0 }, { x: 0, y: 4 }, { x: 4, y: 4 }, { x: 4, y: 8 }]);
  const path = createRoundedPath(edge, 100);
  const points = flattenPath(path);
  assert.ok(points.every((point) => Number.isFinite(point.x) && Number.isFinite(point.y)));
  assert.ok(points.every((point) => point.x >= 0 && point.x <= 4 && point.y >= 0 && point.y <= 8));
  assert.deepEqual(createRoundedPath(edge, 0).map((command) => command.point), edge.points);
  assert.equal(createRoundedPath(edge, 0).some((command) => command.kind === "curve"), false);
});

test("crossing gaps separate straight and rounded connections without cutting shared endpoints", () => {
  const paths = createConnectionPaths([
    connection([{ x: 0, y: 0 }, { x: 0, y: 40 }, { x: 60, y: 40 }]),
    connection([{ x: -10, y: 38 }, { x: 20, y: 38 }])
  ], 12);
  const first = paths[0];
  const second = paths[1];
  assert.ok(first && second);
  const crossings = intersections(flattenPath(first.path), flattenPath(second.path));
  assert.equal(crossings.length, 1);
  assert.ok(crossings[0]!.x > 0);
  assert.equal(first.gaps.length, 1);
  assert.equal(second.gaps.length, 0);
  assert.ok(gapCovers(first, crossings[0]!));
  const joined = createConnectionPaths([
    connection([{ x: 0, y: 0 }, { x: 50, y: 0 }]),
    connection([{ x: 0, y: 0 }, { x: 0, y: 50 }])
  ], 12);
  assert.ok(joined.every((path) => path.gaps.length === 0));
});

test("libavoid routes self-loops and keeps independent diagrams isolated", () => {
  const doc = parseDaisymaid("daisymaid row\n  A[\"Loop\"]\n  B[\"Obstacle\"]\n  A --> A");
  const layout = layoutDiagram(doc);
  const first = routeDiagram(doc, layout);
  const points = first.edges[0]?.points;
  assert.ok(points && points.length >= 4);
  assert.notDeepEqual(points[0], points[points.length - 1]);
  for (let index = 1; index < points.length; index++) {
    assert.ok(points[index]!.x === points[index - 1]!.x || points[index]!.y === points[index - 1]!.y);
  }
  const empty = parseDaisymaid("daisymaid column\n  Only[\"No connections\"]");
  assert.equal(routeDiagram(empty, layoutDiagram(empty)).edges.length, 0);
  assert.deepEqual(routeDiagram(doc, layout).edges, first.edges);
});

test("chat diagram reduces crossings, separates shared lanes, and keeps arrows clear of boxes", () => {
  const source = readFileSync(resolve(process.cwd(), "../diagrams/androidApp-chat-map.md"), "utf8");
  const doc = parseDaisymaid(extractDaisymaidBlock(source)!);
  const routed = routeDiagram(doc, layoutDiagram(doc));
  const paths = createConnectionPaths(routed.edges.map((edge) => ({ ...edge.def, points: edge.points })), doc.config.cornerRadius);
  const flattened = paths.map((path) => flattenPath(path.path));
  assert.ok(doc.edges.length > 0);
  assert.deepEqual(routed.edges.map((edge) => edge.def), doc.edges);
  assert.equal(paths.length, doc.edges.length);
  let crossings = 0;
  let overlaps = 0;
  let totalLength = 0;
  let longDetours = 0;
  for (let i = 0; i < paths.length; i++) {
    const first = paths[i]!;
    const startPoint = first.points[0]!;
    const endPoint = first.points[first.points.length - 1]!;
    const direct = Math.abs(startPoint.x - endPoint.x) + Math.abs(startPoint.y - endPoint.y);
    const length = first.points.slice(1).reduce((sum, point, index) => sum +
      Math.hypot(point.x - first.points[index]!.x, point.y - first.points[index]!.y), 0);
    totalLength += length;
    if (length > direct * 1.6 && length - direct > 200) {
      longDetours++;
    }
    for (let j = i + 1; j < paths.length; j++) {
      const second = paths[j]!;
      crossings += intersections(first.points, second.points).length;
      for (const point of intersections(flattened[i]!, flattened[j]!)) {
        assert.ok(gapCovers(first, point) || gapCovers(second, point), `Visible crossing between connections ${i} and ${j}`);
      }
      for (let a = 1; a < first.points.length; a++) {
        const p = first.points[a - 1]!;
        const q = first.points[a]!;
        for (let b = 1; b < second.points.length; b++) {
          const r = second.points[b - 1]!;
          const s = second.points[b]!;
          const horizontal = Math.abs(p.y - q.y) < 0.01;
          if (horizontal !== (Math.abs(r.y - s.y) < 0.01)) {
            continue;
          }
          const sameLine = Math.abs(horizontal ? p.y - r.y : p.x - r.x) < 0.01;
          const start = Math.max(Math.min(horizontal ? p.x : p.y, horizontal ? q.x : q.y), Math.min(horizontal ? r.x : r.y, horizontal ? s.x : s.y));
          const end = Math.min(Math.max(horizontal ? p.x : p.y, horizontal ? q.x : q.y), Math.max(horizontal ? r.x : r.y, horizontal ? s.x : s.y));
          if (sameLine && end - start > 0.1) {
            overlaps++;
          }
        }
      }
    }
    for (const box of routed.layout.boxes.values()) {
      const rect = box.rect;
      for (const point of flattened[i]!) {
        assert.equal(point.x > rect.x + 0.01 && point.x < rect.x + rect.width - 0.01 &&
          point.y > rect.y + 0.01 && point.y < rect.y + rect.height - 0.01, false,
        `Connection ${i} enters box ${box.id}`);
      }
      for (let index = 1; index < first.points.length; index++) {
        const a = first.points[index - 1]!;
        const b = first.points[index]!;
        assert.equal(Math.max(a.x, b.x) > rect.x + 0.01 && Math.min(a.x, b.x) < rect.x + rect.width - 0.01 &&
          Math.max(a.y, b.y) > rect.y + 0.01 && Math.min(a.y, b.y) < rect.y + rect.height - 0.01, false);
      }
    }
  }
  assert.ok(crossings < 125, `Expected fewer than 125 crossings, got ${crossings}`);
  assert.equal(overlaps, 0);
  assert.ok(totalLength < 71000, `Expected shorter routes, got ${totalLength}`);
  assert.ok(longDetours <= 4, `Expected at most 4 long detours, got ${longDetours}`);
});
