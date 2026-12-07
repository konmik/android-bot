import type { EdgeAppearance, Point } from "./types.js";

export interface Connection extends EdgeAppearance {
  readonly points: readonly Point[];
}

export type PathCommand =
  | { readonly kind: "move"; readonly point: Point }
  | { readonly kind: "line"; readonly point: Point }
  | { readonly kind: "curve"; readonly point: Point; readonly control1: Point; readonly control2: Point };

export interface CrossingGap extends Point {
  readonly radius: number;
}

export interface ConnectionPath extends Connection {
  readonly path: readonly PathCommand[];
  readonly gaps: readonly CrossingGap[];
}

function insetEndpoint(endpoint: Point, neighbor: Point): Point {
  const length = Math.hypot(neighbor.x - endpoint.x, neighbor.y - endpoint.y);
  const pull = length > 1 ? Math.min(1, length * 0.4) / length : 0;
  return {
    x: endpoint.x + (neighbor.x - endpoint.x) * pull,
    y: endpoint.y + (neighbor.y - endpoint.y) * pull
  };
}

export function createRoundedPath(connection: Connection, radius: number): readonly PathCommand[] {
  const points = [...connection.points];
  const first = points[0];
  const second = points[1];
  const last = points[points.length - 1];
  const beforeLast = points[points.length - 2];
  if (!first || !second || !last || !beforeLast) {
    return [];
  }
  const start = connection.startArrow === "point" ? insetEndpoint(first, second) : first;
  const end = connection.endArrow === "point" ? insetEndpoint(last, beforeLast) : last;
  points[0] = start;
  points[points.length - 1] = end;
  const path: PathCommand[] = [{ kind: "move", point: start }];
  for (let index = 1; index < points.length; index++) {
    const current = points[index];
    const previous = points[index - 1];
    const next = points[index + 1];
    if (!current || !previous) {
      continue;
    }
    if (!next || radius === 0) {
      path.push({ kind: "line", point: current });
      continue;
    }
    const length1 = Math.hypot(current.x - previous.x, current.y - previous.y);
    const length2 = Math.hypot(next.x - current.x, next.y - current.y);
    if (length1 < 1e-5 || length2 < 1e-5) {
      path.push({ kind: "line", point: current });
      continue;
    }
    const incoming = { x: (current.x - previous.x) / length1, y: (current.y - previous.y) / length1 };
    const outgoing = { x: (next.x - current.x) / length2, y: (next.y - current.y) / length2 };
    const angle = Math.acos(Math.max(-1, Math.min(1, incoming.x * outgoing.x + incoming.y * outgoing.y)));
    if (angle < 1e-5 || Math.abs(Math.PI - angle) < 1e-5) {
      path.push({ kind: "line", point: current });
      continue;
    }
    const tangent = Math.tan(angle / 2);
    const cut = Math.min(radius * tangent, length1 / 2, length2 / 2);
    const handle = (4 / 3) * Math.tan(angle / 4) * cut / tangent;
    const curveStart = { x: current.x - incoming.x * cut, y: current.y - incoming.y * cut };
    const curveEnd = { x: current.x + outgoing.x * cut, y: current.y + outgoing.y * cut };
    path.push(
      { kind: "line", point: curveStart },
      {
        kind: "curve",
        control1: { x: curveStart.x + incoming.x * handle, y: curveStart.y + incoming.y * handle },
        control2: { x: curveEnd.x - outgoing.x * handle, y: curveEnd.y - outgoing.y * handle },
        point: curveEnd
      }
    );
  }
  return path;
}

export function flattenPath(path: readonly PathCommand[]): readonly Point[] {
  const points: Point[] = [];
  for (const command of path) {
    const previous = points[points.length - 1];
    if (command.kind !== "curve" || !previous) {
      points.push(command.point);
      continue;
    }
    const steps = Math.max(8, Math.ceil(Math.hypot(command.point.x - previous.x, command.point.y - previous.y) / 2));
    for (let index = 1; index <= steps; index++) {
      const t = index / steps;
      const u = 1 - t;
      points.push({
        x: u ** 3 * previous.x + 3 * u ** 2 * t * command.control1.x + 3 * u * t ** 2 * command.control2.x + t ** 3 * command.point.x,
        y: u ** 3 * previous.y + 3 * u ** 2 * t * command.control1.y + 3 * u * t ** 2 * command.control2.y + t ** 3 * command.point.y
      });
    }
  }
  return points;
}

function intersection(a: Point, b: Point, c: Point, d: Point): (Point & { readonly sine: number }) | undefined {
  const dx1 = b.x - a.x;
  const dy1 = b.y - a.y;
  const dx2 = d.x - c.x;
  const dy2 = d.y - c.y;
  const determinant = dx1 * dy2 - dy1 * dx2;
  if (Math.abs(determinant) < 1e-8) {
    return undefined;
  }
  const t = ((c.x - a.x) * dy2 - (c.y - a.y) * dx2) / determinant;
  const u = ((c.x - a.x) * dy1 - (c.y - a.y) * dx1) / determinant;
  if (t < -1e-8 || t > 1 + 1e-8 || u < -1e-8 || u > 1 + 1e-8) {
    return undefined;
  }
  return {
    x: a.x + dx1 * t,
    y: a.y + dy1 * t,
    sine: Math.abs(determinant) / (Math.hypot(dx1, dy1) * Math.hypot(dx2, dy2))
  };
}

export function createConnectionPaths(connections: readonly Connection[], radius: number): readonly ConnectionPath[] {
  const paths = connections.map((connection) => ({
    ...connection,
    path: createRoundedPath(connection, radius),
    gaps: [] as CrossingGap[]
  }));
  const flattened = paths.map((connection) => flattenPath(connection.path));
  for (const [index, points] of flattened.entries()) {
    const path = paths[index];
    if (!path) {
      continue;
    }
    for (let otherIndex = index + 1; otherIndex < flattened.length; otherIndex++) {
      const other = flattened[otherIndex];
      const otherPath = paths[otherIndex];
      if (!other || !otherPath) {
        continue;
      }
      for (let i = 1; i < points.length; i++) {
        const a = points[i - 1];
        const b = points[i];
        if (!a || !b) {
          continue;
        }
        for (let j = 1; j < other.length; j++) {
          const c = other[j - 1];
          const d = other[j];
          if (!c || !d) {
            continue;
          }
          const crossing = intersection(a, b, c, d);
          if (!crossing) {
            continue;
          }
          const sharedEndpoint = [points[0], points[points.length - 1]].some((endpoint) =>
            endpoint && Math.hypot(endpoint.x - crossing.x, endpoint.y - crossing.y) < 0.01 &&
            [other[0], other[other.length - 1]].some((otherEndpoint) => otherEndpoint &&
              Math.hypot(otherEndpoint.x - crossing.x, otherEndpoint.y - crossing.y) < 0.01));
          if (sharedEndpoint) {
            continue;
          }
          const width = (path.style === "thick" ? 2.5 : 1.25) + (otherPath.style === "thick" ? 2.5 : 1.25);
          const gap = { x: crossing.x, y: crossing.y, radius: Math.max(5, width / (2 * Math.max(0.1, crossing.sine)) + 2) };
          const existing = path.gaps.find((point) => Math.hypot(point.x - gap.x, point.y - gap.y) < 0.5);
          if (existing) {
            const position = path.gaps.indexOf(existing);
            path.gaps[position] = { ...existing, radius: Math.max(existing.radius, gap.radius) };
          } else {
            path.gaps.push(gap);
          }
        }
      }
    }
  }
  return paths;
}
