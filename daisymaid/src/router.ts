import {
  GROUP_TITLE_FONT_SIZE,
  LEGEND_FONT_SIZE,
  measureEdgeLabelBox,
  measureLineWidth
} from "./measure.js";
import type {
  DiagramDocument,
  EdgeDefinition,
  GroupId,
  LayoutResult,
  LegendItem,
  NodeId,
  PlacedBox,
  PlacedEdgeLabel,
  PlacedGroup,
  PlacedLegend,
  PlacedLegendItem,
  Point,
  PortSide,
  Rect,
  RoutedDiagram,
  RoutedEdge
} from "./types.js";

const PORT_CORNER_MARGIN = 14;
const DEFAULT_STUB_LENGTH = 24;
const MIN_STUB_LENGTH = 12;
const BOX_CLEARANCE = 6;
const LANE_SPACING = 12;
const BEND_PENALTY = 45;
const CROSSING_PENALTY = 95;
const OVERLAP_PENALTY = 650;
const OUTSIDE_GROUP_PENALTY_PER_PX = 0.45;
const UNRELATED_GROUP_PENALTY_PER_PX = 3.2;
const UNRELATED_GROUP_ENTRY_PENALTY = 140;
const GROUP_TITLE_PENALTY = 220;

const LEGEND_ROW_HEIGHT = 28;
const LEGEND_PAD_X = 14;
const LEGEND_PAD_Y = 12;
const LEGEND_SAMPLE_WIDTH = 56;
const LEGEND_SAMPLE_GAP = 12;

const SIDE_NORMAL: Readonly<Record<PortSide, Point>> = {
  top: { x: 0, y: -1 },
  bottom: { x: 0, y: 1 },
  left: { x: -1, y: 0 },
  right: { x: 1, y: 0 }
};

interface EdgePorts {
  readonly edge: EdgeDefinition;
  readonly sourceSide: PortSide;
  readonly targetSide: PortSide;
  sourcePoint: Point;
  targetPoint: Point;
}

interface PortAttachment {
  readonly edgeIndex: number;
  readonly ports: EdgePorts;
  readonly isSource: boolean;
  readonly otherCenterX: number;
  readonly otherCenterY: number;
  readonly ownCenterX: number;
  readonly ownCenterY: number;
  readonly hasLabel: boolean;
  readonly isDownwardOrRightward: boolean;
}

interface SideBucket {
  readonly box: PlacedBox;
  readonly side: PortSide;
  readonly list: PortAttachment[];
}

interface RoutingGrid {
  readonly xs: readonly number[];
  readonly ys: readonly number[];
}

interface BoundsAccumulator {
  minX: number;
  minY: number;
  maxX: number;
  maxY: number;
}

interface Segment {
  readonly x1: number;
  readonly y1: number;
  readonly x2: number;
  readonly y2: number;
  readonly horizontal: boolean;
}

interface HeapItem {
  readonly state: number;
  readonly f: number;
}

class MinHeap {
  private readonly items: HeapItem[] = [];

  get size(): number {
    return this.items.length;
  }

  push(item: HeapItem): void {
    this.items.push(item);
    let idx = this.items.length - 1;
    while (idx > 0) {
      const parent = (idx - 1) >> 1;
      const parentItem = this.items[parent];
      if (!parentItem || parentItem.f <= item.f) {
        break;
      }
      this.items[parent] = item;
      this.items[idx] = parentItem;
      idx = parent;
    }
  }

  pop(): HeapItem | undefined {
    const top = this.items[0];
    const last = this.items.pop();
    if (this.items.length === 0 || !last) {
      return top;
    }
    this.items[0] = last;
    let idx = 0;
    while (true) {
      const left = idx * 2 + 1;
      const right = left + 1;
      let smallest = idx;
      let best = last;
      const leftItem = this.items[left];
      if (leftItem && leftItem.f < best.f) {
        smallest = left;
        best = leftItem;
      }
      const rightItem = this.items[right];
      if (rightItem && rightItem.f < best.f) {
        smallest = right;
        best = rightItem;
      }
      if (smallest === idx) {
        break;
      }
      this.items[idx] = best;
      this.items[smallest] = last;
      idx = smallest;
    }
    return top;
  }
}

function rectCenterX(rect: Rect): number {
  return rect.x + rect.width / 2;
}

function rectCenterY(rect: Rect): number {
  return rect.y + rect.height / 2;
}

function inflateRect(rect: Rect, padding: number): Rect {
  return {
    x: rect.x - padding,
    y: rect.y - padding,
    width: rect.width + padding * 2,
    height: rect.height + padding * 2
  };
}

function rectsOverlap(first: Rect, second: Rect, padding = 0): boolean {
  return (
    first.x - padding < second.x + second.width &&
    first.x + first.width + padding > second.x &&
    first.y - padding < second.y + second.height &&
    first.y + first.height + padding > second.y
  );
}

function segmentIntersectsRect(
  x1: number,
  y1: number,
  x2: number,
  y2: number,
  rect: Rect
): boolean {
  return (
    Math.max(x1, x2) > rect.x &&
    Math.min(x1, x2) < rect.x + rect.width &&
    Math.max(y1, y2) > rect.y &&
    Math.min(y1, y2) < rect.y + rect.height
  );
}

function segmentHitsAnyRect(
  x1: number,
  y1: number,
  x2: number,
  y2: number,
  rects: readonly Rect[]
): boolean {
  return rects.some((rect) => segmentIntersectsRect(x1, y1, x2, y2, rect));
}

function isPointInsideRect(x: number, y: number, rect: Rect): boolean {
  return (
    x > rect.x &&
    x < rect.x + rect.width &&
    y > rect.y &&
    y < rect.y + rect.height
  );
}

export function choosePortSides(
  source: Rect,
  target: Rect
): { readonly sourceSide: PortSide; readonly targetSide: PortSide } {
  const tolerance = 4;
  if (target.y >= source.y + source.height - tolerance) {
    return { sourceSide: "bottom", targetSide: "top" };
  }
  if (source.y >= target.y + target.height - tolerance) {
    return { sourceSide: "top", targetSide: "bottom" };
  }
  if (target.x >= source.x + source.width - tolerance) {
    return { sourceSide: "right", targetSide: "left" };
  }
  if (source.x >= target.x + target.width - tolerance) {
    return { sourceSide: "left", targetSide: "right" };
  }
  const dx = target.x + target.width / 2 - (source.x + source.width / 2);
  const dy = target.y + target.height / 2 - (source.y + source.height / 2);
  if (Math.abs(dy) >= Math.abs(dx)) {
    return dy >= 0
      ? { sourceSide: "bottom", targetSide: "top" }
      : { sourceSide: "top", targetSide: "bottom" };
  }
  return dx >= 0
    ? { sourceSide: "right", targetSide: "left" }
    : { sourceSide: "left", targetSide: "right" };
}

function portFraction(index: number, count: number): number {
  return count <= 1 ? 0.5 : (index + 0.25) / (count - 0.5);
}

function assignPorts(
  edges: readonly EdgeDefinition[],
  boxes: ReadonlyMap<NodeId, PlacedBox>
): EdgePorts[] {
  const assignments: EdgePorts[] = [];
  const sideBuckets = new Map<string, SideBucket>();

  const addAttachment = (
    box: PlacedBox,
    side: PortSide,
    attachment: PortAttachment
  ): void => {
    const key = `${box.id}:${side}`;
    const bucket = sideBuckets.get(key);
    if (bucket) {
      bucket.list.push(attachment);
    } else {
      sideBuckets.set(key, { box, side, list: [attachment] });
    }
  };

  for (const [i, edge] of edges.entries()) {
    const source = boxes.get(edge.from);
    const target = boxes.get(edge.to);
    if (!source || !target) {
      continue;
    }
    const sides =
      edge.from === edge.to
        ? { sourceSide: "right" as const, targetSide: "right" as const }
        : choosePortSides(source.rect, target.rect);

    const sx = rectCenterX(source.rect);
    const sy = rectCenterY(source.rect);
    const tx = rectCenterX(target.rect);
    const ty = rectCenterY(target.rect);

    const ports: EdgePorts = {
      edge,
      sourceSide: sides.sourceSide,
      targetSide: sides.targetSide,
      sourcePoint: { x: sx, y: sy },
      targetPoint: { x: tx, y: ty }
    };
    assignments.push(ports);

    const hasLabel = edge.label !== undefined && edge.label.length > 0;
    const isDownwardOrRightward =
      sides.sourceSide === "bottom" || sides.sourceSide === "right";

    addAttachment(source, sides.sourceSide, {
      edgeIndex: i,
      ports,
      isSource: true,
      otherCenterX: tx,
      otherCenterY: ty,
      ownCenterX: sx,
      ownCenterY: sy,
      hasLabel,
      isDownwardOrRightward
    });
    addAttachment(target, sides.targetSide, {
      edgeIndex: i,
      ports,
      isSource: false,
      otherCenterX: sx,
      otherCenterY: sy,
      ownCenterX: tx,
      ownCenterY: ty,
      hasLabel,
      isDownwardOrRightward
    });
  }

  for (const { box, side, list } of sideBuckets.values()) {
    const isHorizontalSide = side === "top" || side === "bottom";

    list.sort((a, b) => {
      const aPrimary = isHorizontalSide ? a.otherCenterX : a.otherCenterY;
      const bPrimary = isHorizontalSide ? b.otherCenterX : b.otherCenterY;
      if (Math.abs(aPrimary - bPrimary) > 2) {
        return aPrimary - bPrimary;
      }
      const ae = a.ports.edge;
      const be = b.ports.edge;
      const samePair =
        (ae.from === be.from && ae.to === be.to) ||
        (ae.from === be.to && ae.to === be.from);
      if (samePair) {
        if (a.hasLabel !== b.hasLabel) {
          return a.hasLabel ? 1 : -1;
        }
        if (a.isDownwardOrRightward !== b.isDownwardOrRightward) {
          return a.isDownwardOrRightward ? -1 : 1;
        }
        return a.edgeIndex - b.edgeIndex;
      }
      const aSpan = isHorizontalSide
        ? Math.abs(a.otherCenterY - a.ownCenterY)
        : Math.abs(a.otherCenterX - a.ownCenterX);
      const bSpan = isHorizontalSide
        ? Math.abs(b.otherCenterY - b.ownCenterY)
        : Math.abs(b.otherCenterX - b.ownCenterX);
      if (Math.abs(aSpan - bSpan) > 2) {
        return aSpan - bSpan;
      }
      return a.edgeIndex - b.edgeIndex;
    });

    const sideLen = isHorizontalSide ? box.rect.width : box.rect.height;
    const margin = Math.min(PORT_CORNER_MARGIN, sideLen / 7);
    const usable = Math.max(0, sideLen - margin * 2);

    for (const [k, att] of list.entries()) {
      const offset = margin + usable * portFraction(k, list.length);
      const pt: Point =
        side === "top"
          ? { x: box.rect.x + offset, y: box.rect.y }
          : side === "bottom"
            ? { x: box.rect.x + offset, y: box.rect.y + box.rect.height }
            : side === "left"
              ? { x: box.rect.x, y: box.rect.y + offset }
              : { x: box.rect.x + box.rect.width, y: box.rect.y + offset };

      if (att.isSource) {
        att.ports.sourcePoint = pt;
      } else {
        att.ports.targetPoint = pt;
      }
    }
  }

  return assignments;
}

function computePortStub(
  port: Point,
  side: PortSide,
  allBoxes: readonly PlacedBox[],
  ownerId: NodeId
): Point {
  const n = SIDE_NORMAL[side];
  const horiz = side === "left" || side === "right";
  const perp = horiz ? port.y : port.x;
  let maxDist = DEFAULT_STUB_LENGTH;

  for (const other of allBoxes) {
    if (other.id === ownerId) {
      continue;
    }
    const r = other.rect;
    const perpStart = horiz ? r.y : r.x;
    const perpEnd = horiz ? r.y + r.height : r.x + r.width;
    if (perp < perpStart - 4 || perp > perpEnd + 4) {
      continue;
    }
    const gap =
      side === "bottom"
        ? r.y - port.y
        : side === "top"
          ? port.y - (r.y + r.height)
          : side === "right"
            ? r.x - port.x
            : port.x - (r.x + r.width);
    if (gap >= 0) {
      maxDist = Math.min(maxDist, gap / 2);
    }
  }

  const dist = Math.max(MIN_STUB_LENGTH, Math.round(maxDist * 10) / 10);
  return { x: port.x + n.x * dist, y: port.y + n.y * dist };
}

function collectSortedCoords(
  exact: readonly number[],
  soft: readonly number[],
  mergeTolerance: number
): number[] {
  const combined: number[] = [];
  for (const v of [...exact].sort((a, b) => a - b)) {
    const prev = combined[combined.length - 1];
    if (prev === undefined || Math.abs(v - prev) > 0.25) {
      combined.push(v);
    }
  }
  for (const v of [...soft].sort((a, b) => a - b)) {
    if (!combined.some((existing) => Math.abs(v - existing) < mergeTolerance)) {
      combined.push(v);
    }
  }
  combined.sort((a, b) => a - b);
  return combined;
}

function findNearestIndex(sorted: readonly number[], value: number): number {
  let lo = 0;
  let hi = sorted.length - 1;
  while (lo < hi) {
    const mid = (lo + hi) >> 1;
    if ((sorted[mid] ?? 0) < value) {
      lo = mid + 1;
    } else {
      hi = mid;
    }
  }
  if (lo > 0) {
    const prev = sorted[lo - 1] ?? 0;
    const cur = sorted[lo] ?? 0;
    if (Math.abs(prev - value) < Math.abs(cur - value)) {
      return lo - 1;
    }
  }
  return lo;
}

function buildRoutingGrid(
  boxes: readonly PlacedBox[],
  groups: readonly PlacedGroup[],
  stubs: readonly { readonly sourceStub: Point; readonly targetStub: Point }[],
  bounds: Rect
): RoutingGrid {
  const exactX: number[] = [];
  const exactY: number[] = [];
  const softX: number[] = [];
  const softY: number[] = [];

  for (const pair of stubs) {
    exactX.push(pair.sourceStub.x, pair.targetStub.x);
    exactY.push(pair.sourceStub.y, pair.targetStub.y);
  }

  const xLefts: number[] = [];
  const xRights: number[] = [];
  const yTops: number[] = [];
  const yBottoms: number[] = [];

  for (const box of boxes) {
    const r = box.rect;
    xLefts.push(r.x);
    xRights.push(r.x + r.width);
    yTops.push(r.y);
    yBottoms.push(r.y + r.height);
    softX.push(
      r.x - 16,
      r.x + r.width + 16,
      r.x + r.width + 54,
      r.x + r.width + 104,
      r.x - 54,
      r.x - 104
    );
    softY.push(r.y - 16, r.y + r.height + 16);
  }

  for (const group of groups) {
    const r = group.rect;
    softX.push(
      r.x - 20,
      r.x - 38,
      r.x + r.width + 20,
      r.x + r.width + 38,
      r.x + 14,
      r.x + r.width - 14
    );
    softY.push(r.y - 18, r.y + r.height + 18);
  }

  xLefts.sort((a, b) => a - b);
  xRights.sort((a, b) => a - b);
  for (const right of xRights) {
    for (const left of xLefts) {
      if (left > right + 8) {
        softX.push((right + left) / 2);
        break;
      }
    }
  }

  yTops.sort((a, b) => a - b);
  yBottoms.sort((a, b) => a - b);
  for (const bottom of yBottoms) {
    for (const top of yTops) {
      if (top > bottom + 8) {
        softY.push((bottom + top) / 2);
        if (top - bottom > 44) {
          softY.push(bottom + (top - bottom) * 0.28, bottom + (top - bottom) * 0.72);
        }
        break;
      }
    }
  }

  softX.push(
    bounds.x - 22,
    bounds.x - 42,
    bounds.x + bounds.width + 22,
    bounds.x + bounds.width + 42
  );
  softY.push(bounds.y - 22, bounds.y + bounds.height + 22);

  return {
    xs: collectSortedCoords(exactX, softX, 4),
    ys: collectSortedCoords(exactY, softY, 4)
  };
}

function segmentsFromPoints(points: readonly Point[]): Segment[] {
  const result: Segment[] = [];
  for (let i = 0; i < points.length - 1; i++) {
    const a = points[i];
    const b = points[i + 1];
    if (!a || !b || (Math.abs(a.x - b.x) < 0.01 && Math.abs(a.y - b.y) < 0.01)) {
      continue;
    }
    result.push({
      x1: a.x,
      y1: a.y,
      x2: b.x,
      y2: b.y,
      horizontal: Math.abs(a.y - b.y) < 0.5
    });
  }
  return result;
}

function computeSegmentConflictPenalty(
  x1: number,
  y1: number,
  x2: number,
  y2: number,
  horizontal: boolean,
  existing: readonly Segment[]
): number {
  let penalty = 0;
  const minX = Math.min(x1, x2);
  const maxX = Math.max(x1, x2);
  const minY = Math.min(y1, y2);
  const maxY = Math.max(y1, y2);

  for (const seg of existing) {
    const sMinX = Math.min(seg.x1, seg.x2);
    const sMaxX = Math.max(seg.x1, seg.x2);
    const sMinY = Math.min(seg.y1, seg.y2);
    const sMaxY = Math.max(seg.y1, seg.y2);

    if (horizontal && seg.horizontal) {
      if (Math.abs(y1 - seg.y1) < 2 && maxX > sMinX + 0.5 && minX < sMaxX - 0.5) {
        penalty += OVERLAP_PENALTY;
      }
    } else if (!horizontal && !seg.horizontal) {
      if (Math.abs(x1 - seg.x1) < 2 && maxY > sMinY + 0.5 && minY < sMaxY - 0.5) {
        penalty += OVERLAP_PENALTY;
      }
    } else if (horizontal) {
      if (seg.x1 > minX + 0.5 && seg.x1 < maxX - 0.5 && y1 > sMinY + 0.5 && y1 < sMaxY - 0.5) {
        penalty += CROSSING_PENALTY;
      }
    } else {
      if (x1 > sMinX + 0.5 && x1 < sMaxX - 0.5 && seg.y1 > minY + 0.5 && seg.y1 < maxY - 0.5) {
        penalty += CROSSING_PENALTY;
      }
    }
  }

  return penalty;
}

interface RoutePenalties {
  readonly sharedGroupRect: Rect | undefined;
  readonly unrelatedGroupRects: readonly Rect[];
  readonly groupTitleRects: readonly Rect[];
}

const CARDINAL_STEPS: readonly {
  readonly dx: number;
  readonly dy: number;
  readonly dir: number;
}[] = [
  { dx: 1, dy: 0, dir: 0 },
  { dx: -1, dy: 0, dir: 0 },
  { dx: 0, dy: 1, dir: 1 },
  { dx: 0, dy: -1, dir: 1 }
];

function findOrthogonalPath(
  grid: RoutingGrid,
  startStub: Point,
  endStub: Point,
  startHorizontal: boolean,
  endHorizontal: boolean,
  obstacles: readonly Rect[],
  existingSegments: readonly Segment[],
  penalties: RoutePenalties
): Point[] | null {
  const { xs, ys } = grid;
  const nx = xs.length;
  const ny = ys.length;
  const startIx = findNearestIndex(xs, startStub.x);
  const startIy = findNearestIndex(ys, startStub.y);
  const goalIx = findNearestIndex(xs, endStub.x);
  const goalIy = findNearestIndex(ys, endStub.y);

  const totalStates = nx * ny * 2;
  const gScore = new Float64Array(totalStates);
  gScore.fill(Number.POSITIVE_INFINITY);
  const cameFrom = new Int32Array(totalStates);
  cameFrom.fill(-1);
  const closed = new Uint8Array(totalStates);

  const encode = (ix: number, iy: number, dir: number): number =>
    (iy * nx + ix) * 2 + dir;

  const startState = encode(startIx, startIy, startHorizontal ? 0 : 1);
  const goalDir = endHorizontal ? 0 : 1;
  const startX = xs[startIx] ?? startStub.x;
  const startY = ys[startIy] ?? startStub.y;
  const goalX = xs[goalIx] ?? endStub.x;
  const goalY = ys[goalIy] ?? endStub.y;

  const heap = new MinHeap();
  gScore[startState] = 0;
  heap.push({
    state: startState,
    f: Math.abs(goalX - startX) + Math.abs(goalY - startY)
  });

  let foundGoalState = -1;

  while (heap.size > 0) {
    const popped = heap.pop();
    if (!popped) {
      break;
    }
    const state = popped.state;
    if (closed[state] === 1) {
      continue;
    }
    closed[state] = 1;

    const dir = state & 1;
    const cell = state >> 1;
    const ix = cell % nx;
    const iy = (cell - ix) / nx;

    if (ix === goalIx && iy === goalIy) {
      foundGoalState = state;
      break;
    }

    const cx = xs[ix] ?? 0;
    const cy = ys[iy] ?? 0;
    const curG = gScore[state] ?? Number.POSITIVE_INFINITY;
    const isStartEndpoint = ix === startIx && iy === startIy;

    for (const step of CARDINAL_STEPS) {
      const nix = ix + step.dx;
      const niy = iy + step.dy;
      if (nix < 0 || nix >= nx || niy < 0 || niy >= ny) {
        continue;
      }
      const nextState = encode(nix, niy, step.dir);
      if (closed[nextState] === 1) {
        continue;
      }
      const nxCoord = xs[nix] ?? 0;
      const nyCoord = ys[niy] ?? 0;
      const isTargetEndpoint = nix === goalIx && niy === goalIy;

      const blocked = obstacles.some(
        (obs) =>
          segmentIntersectsRect(cx, cy, nxCoord, nyCoord, obs) &&
          !(
            (isStartEndpoint && isPointInsideRect(cx, cy, obs)) ||
            (isTargetEndpoint && isPointInsideRect(nxCoord, nyCoord, obs))
          )
      );
      if (blocked) {
        continue;
      }

      const dist = Math.abs(nxCoord - cx) + Math.abs(nyCoord - cy);
      let cost = dist;
      if (step.dir !== dir) {
        cost += BEND_PENALTY;
      }
      if (isTargetEndpoint && step.dir !== goalDir) {
        cost += BEND_PENALTY * 0.5;
      }
      cost += computeSegmentConflictPenalty(
        cx,
        cy,
        nxCoord,
        nyCoord,
        step.dir === 0,
        existingSegments
      );

      const midX = (cx + nxCoord) / 2;
      const midY = (cy + nyCoord) / 2;

      if (
        penalties.sharedGroupRect &&
        !isPointInsideRect(midX, midY, penalties.sharedGroupRect)
      ) {
        cost += dist * OUTSIDE_GROUP_PENALTY_PER_PX;
      }

      for (const unrelated of penalties.unrelatedGroupRects) {
        if (isPointInsideRect(midX, midY, unrelated)) {
          cost += dist * UNRELATED_GROUP_PENALTY_PER_PX;
          if (!isPointInsideRect(cx, cy, unrelated)) {
            cost += UNRELATED_GROUP_ENTRY_PENALTY;
          }
        }
      }

      for (const titleRect of penalties.groupTitleRects) {
        if (segmentIntersectsRect(cx, cy, nxCoord, nyCoord, titleRect)) {
          cost += GROUP_TITLE_PENALTY;
        }
      }

      const tentativeG = curG + cost;
      if (tentativeG < (gScore[nextState] ?? Number.POSITIVE_INFINITY)) {
        gScore[nextState] = tentativeG;
        cameFrom[nextState] = state;
        heap.push({
          state: nextState,
          f: tentativeG + Math.abs(goalX - nxCoord) + Math.abs(goalY - nyCoord)
        });
      }
    }
  }

  if (foundGoalState === -1) {
    return null;
  }

  const path: Point[] = [];
  let trace = foundGoalState;
  while (trace !== -1) {
    const cell = trace >> 1;
    const ix = cell % nx;
    const iy = (cell - ix) / nx;
    path.push({ x: xs[ix] ?? 0, y: ys[iy] ?? 0 });
    trace = cameFrom[trace] ?? -1;
  }
  path.reverse();
  return path;
}

function simplifyPolyline(points: readonly Point[]): Point[] {
  const deduped: Point[] = [];
  for (const pt of points) {
    const prev = deduped[deduped.length - 1];
    if (!prev || Math.abs(prev.x - pt.x) > 0.05 || Math.abs(prev.y - pt.y) > 0.05) {
      deduped.push(pt);
    }
  }
  const first = deduped[0];
  const last = deduped[deduped.length - 1];
  if (deduped.length <= 2 || !first || !last) {
    return deduped;
  }
  const result: Point[] = [first];
  for (let i = 1; i < deduped.length - 1; i++) {
    const prev = result[result.length - 1];
    const curr = deduped[i];
    const next = deduped[i + 1];
    if (!prev || !curr || !next) {
      continue;
    }
    const sameX = Math.abs(prev.x - curr.x) < 0.05 && Math.abs(curr.x - next.x) < 0.05;
    const sameY = Math.abs(prev.y - curr.y) < 0.05 && Math.abs(curr.y - next.y) < 0.05;
    if (!sameX && !sameY) {
      result.push(curr);
    }
  }
  result.push(last);
  return result;
}

function hasStubClearance(
  port: Point,
  adjacent: Point,
  side: PortSide
): boolean {
  const n = SIDE_NORMAL[side];
  const dx = adjacent.x - port.x;
  const dy = adjacent.y - port.y;
  const outward = dx * n.x + dy * n.y;
  const lateral = Math.abs(dx * n.y - dy * n.x);
  return outward >= MIN_STUB_LENGTH && lateral < 0.5;
}

function separateOverlappingLanes(
  polylines: Point[][],
  assignments: readonly EdgePorts[],
  paddedBoxRects: readonly Rect[]
): void {
  interface InteriorSeg {
    readonly edgeIdx: number;
    readonly segIdx: number;
    readonly coord: number;
    readonly minSpan: number;
    readonly maxSpan: number;
  }

  const collectInterior = (horizontal: boolean): InteriorSeg[] => {
    const segs: InteriorSeg[] = [];
    for (const [e, pts] of polylines.entries()) {
      if (!pts || pts.length < 4) {
        continue;
      }
      for (let i = 1; i < pts.length - 2; i++) {
        const a = pts[i];
        const b = pts[i + 1];
        if (!a || !b || (Math.abs(a.y - b.y) < 0.5) !== horizontal) {
          continue;
        }
        const coord = horizontal ? a.y : a.x;
        const minSpan = horizontal ? Math.min(a.x, b.x) : Math.min(a.y, b.y);
        const maxSpan = horizontal ? Math.max(a.x, b.x) : Math.max(a.y, b.y);
        if (maxSpan - minSpan >= 1) {
          segs.push({ edgeIdx: e, segIdx: i, coord, minSpan, maxSpan });
        }
      }
    }
    return segs;
  };

  for (const horizontal of [true, false]) {
    const segs = collectInterior(horizontal);
    segs.sort((a, b) => a.coord - b.coord || a.minSpan - b.minSpan);

    let i = 0;
    while (i < segs.length) {
      const seed = segs[i];
      if (!seed) {
        i++;
        continue;
      }
      const group: InteriorSeg[] = [seed];
      let j = i + 1;
      while (j < segs.length) {
        const cand = segs[j];
        if (!cand || Math.abs(cand.coord - seed.coord) > 1.5) {
          break;
        }
        group.push(cand);
        j++;
      }

      if (group.length > 1) {
        group.sort((a, b) => a.minSpan - b.minSpan || a.maxSpan - b.maxSpan);
        const tracks: number[] = [];
        const assignedTrack: number[] = [];
        for (const seg of group) {
          let track = 0;
          while (track < tracks.length && (tracks[track] ?? -Infinity) > seg.minSpan - 4) {
            track++;
          }
          tracks[track] = seg.maxSpan;
          assignedTrack.push(track);
        }

        const trackCount = tracks.length;
        if (trackCount > 1) {
          for (const [g, seg] of group.entries()) {
            const track = assignedTrack[g];
            if (track === undefined) {
              continue;
            }
            const delta = (track - (trackCount - 1) / 2) * LANE_SPACING;
            if (Math.abs(delta) < 0.5) {
              continue;
            }
            const pts = polylines[seg.edgeIdx];
            const assignment = assignments[seg.edgeIdx];
            const a = pts?.[seg.segIdx];
            const b = pts?.[seg.segIdx + 1];
            if (!pts || !assignment || !a || !b) {
              continue;
            }
            const shiftedA: Point = horizontal
              ? { x: a.x, y: a.y + delta }
              : { x: a.x + delta, y: a.y };
            const shiftedB: Point = horizontal
              ? { x: b.x, y: b.y + delta }
              : { x: b.x + delta, y: b.y };

            const portStart = pts[0];
            const portEnd = pts[pts.length - 1];
            if (
              (seg.segIdx === 1 &&
                portStart &&
                !hasStubClearance(portStart, shiftedA, assignment.sourceSide)) ||
              (seg.segIdx + 1 === pts.length - 2 &&
                portEnd &&
                !hasStubClearance(portEnd, shiftedB, assignment.targetSide))
            ) {
              continue;
            }

            if (
              !segmentHitsAnyRect(
                shiftedA.x,
                shiftedA.y,
                shiftedB.x,
                shiftedB.y,
                paddedBoxRects
              )
            ) {
              pts[seg.segIdx] = shiftedA;
              pts[seg.segIdx + 1] = shiftedB;
            }
          }
        }
      }

      i = j;
    }
  }
}

function spreadParallelLabeledEdges(
  polylines: Point[][],
  assignments: readonly EdgePorts[],
  paddedBoxRects: readonly Rect[]
): void {
  const pairGroups = new Map<string, number[]>();
  for (const [i, a] of assignments.entries()) {
    if (a.edge.label === undefined || a.edge.label.length === 0) {
      continue;
    }
    if (
      (a.sourceSide !== "top" && a.sourceSide !== "bottom") ||
      (a.targetSide !== "top" && a.targetSide !== "bottom")
    ) {
      continue;
    }
    const pairKey =
      a.edge.from < a.edge.to
        ? `${a.edge.from}|${a.edge.to}`
        : `${a.edge.to}|${a.edge.from}`;
    const list = pairGroups.get(pairKey);
    if (list) {
      list.push(i);
    } else {
      pairGroups.set(pairKey, [i]);
    }
  }

  for (const indices of pairGroups.values()) {
    if (indices.length < 2) {
      continue;
    }
    indices.sort((ia, ib) => {
      const pa = assignments[ia];
      const pb = assignments[ib];
      const xa = pa ? (pa.sourcePoint.x + pa.targetPoint.x) / 2 : 0;
      const xb = pb ? (pb.sourcePoint.x + pb.targetPoint.x) / 2 : 0;
      return xa - xb;
    });

    let prevRightEdge = -Infinity;
    for (const [k, idx] of indices.entries()) {
      const a = assignments[idx];
      if (!a || a.edge.label === undefined) {
        continue;
      }
      const labelW = measureEdgeLabelBox(a.edge.label).width;
      const curCenterX = (a.sourcePoint.x + a.targetPoint.x) / 2;

      if (k === 0) {
        prevRightEdge = curCenterX + labelW / 2;
        continue;
      }

      const minNeededX = prevRightEdge + labelW / 2 + 16;
      if (curCenterX < minNeededX) {
        const ySrc = a.sourcePoint.y;
        const yTgt = a.targetPoint.y;
        const dirY = yTgt > ySrc ? 1 : -1;
        const spanY = Math.abs(yTgt - ySrc);
        if (spanY >= 40) {
          const stub = Math.min(18, Math.max(12, spanY * 0.24));
          const y1 = ySrc + dirY * stub;
          const y2 = yTgt - dirY * stub;
          const candidateX = Math.max(
            minNeededX,
            Math.max(a.sourcePoint.x, a.targetPoint.x) + 32
          );
          const clear =
            !segmentHitsAnyRect(candidateX, y1, candidateX, y2, paddedBoxRects) &&
            !segmentHitsAnyRect(a.sourcePoint.x, y1, candidateX, y1, paddedBoxRects) &&
            !segmentHitsAnyRect(candidateX, y2, a.targetPoint.x, y2, paddedBoxRects);
          if (clear) {
            polylines[idx] = simplifyPolyline([
              a.sourcePoint,
              { x: a.sourcePoint.x, y: y1 },
              { x: candidateX, y: y1 },
              { x: candidateX, y: y2 },
              { x: a.targetPoint.x, y: y2 },
              a.targetPoint
            ]);
            prevRightEdge = candidateX + labelW / 2;
            continue;
          }
        }
      }

      prevRightEdge = Math.max(prevRightEdge, curCenterX + labelW / 2);
    }
  }
}

function placeEdgeLabel(
  label: string,
  fallbackAnchor: Point,
  boxRects: readonly Rect[],
  groupTitleRects: readonly Rect[],
  placedLabels: readonly Rect[],
  allEdgeSegments: readonly (readonly Segment[])[],
  edgeIndex: number
): PlacedEdgeLabel {
  const { text, width, height } = measureEdgeLabelBox(label);
  const ownSegments = allEdgeSegments[edgeIndex] ?? [];

  const segs = ownSegments
    .map((s) => ({ ...s, len: Math.hypot(s.x2 - s.x1, s.y2 - s.y1) }))
    .filter((s) => s.len >= 12);

  let bestRect: Rect = {
    x: fallbackAnchor.x - width / 2,
    y: fallbackAnchor.y - height / 2,
    width,
    height
  };
  let bestScore = Number.POSITIVE_INFINITY;

  const fractions = [0.5, 0.36, 0.64, 0.26, 0.74, 0.18, 0.82];
  const lateralShifts = [0, 12, -12, 24, -24, 38, -38];
  const maxSegLen = segs.reduce((max, seg) => Math.max(max, seg.len), 1);

  for (const seg of segs) {
    for (const t of fractions) {
      const baseX = seg.x1 + (seg.x2 - seg.x1) * t;
      const baseY = seg.y1 + (seg.y2 - seg.y1) * t;

      for (const shift of lateralShifts) {
        const cx = seg.horizontal ? baseX : baseX + shift;
        const cy = seg.horizontal ? baseY + shift : baseY;
        const cand: Rect = {
          x: cx - width / 2,
          y: cy - height / 2,
          width,
          height
        };

        let score =
          Math.abs(t - 0.5) * 42 +
          Math.abs(shift) * 3 +
          (1 - seg.len / maxSegLen) * 35;

        if (seg.len < (seg.horizontal ? width * 0.45 : height * 1.1)) {
          score += 55;
        }

        for (const r of boxRects) {
          if (rectsOverlap(cand, r, 5)) {
            score += 100000;
          } else if (rectsOverlap(cand, r, 10)) {
            score += 180;
          }
        }
        for (const r of groupTitleRects) {
          if (rectsOverlap(cand, r, 4)) {
            score += 25000;
          }
        }
        for (const r of placedLabels) {
          if (rectsOverlap(cand, r, 6)) {
            score += 20000;
          }
        }
        for (const [j, segList] of allEdgeSegments.entries()) {
          if (j === edgeIndex) {
            continue;
          }
          for (const otherSeg of segList) {
            if (
              segmentIntersectsRect(
                otherSeg.x1,
                otherSeg.y1,
                otherSeg.x2,
                otherSeg.y2,
                cand
              )
            ) {
              score += 150;
            }
          }
        }

        if (score < bestScore) {
          bestScore = score;
          bestRect = cand;
        }
      }
    }
  }

  return { text, rect: bestRect };
}

function placeLegend(
  legendItems: readonly LegendItem[],
  contentBounds: Rect
): PlacedLegend | undefined {
  if (legendItems.length === 0) {
    return undefined;
  }
  const maxTextW = legendItems.reduce(
    (max, item) => Math.max(max, Math.ceil(measureLineWidth(item.label, LEGEND_FONT_SIZE))),
    0
  );
  const width =
    LEGEND_PAD_X * 2 + LEGEND_SAMPLE_WIDTH + LEGEND_SAMPLE_GAP + maxTextW;
  const height = LEGEND_PAD_Y * 2 + legendItems.length * LEGEND_ROW_HEIGHT;
  const rect: Rect = {
    x: contentBounds.x,
    y: contentBounds.y + contentBounds.height + 28,
    width,
    height
  };
  const sampleStartX = rect.x + LEGEND_PAD_X;
  const sampleEndX = sampleStartX + LEGEND_SAMPLE_WIDTH;
  const labelX = sampleEndX + LEGEND_SAMPLE_GAP;
  const items: PlacedLegendItem[] = legendItems.map((item, idx) => ({
    item,
    y: rect.y + LEGEND_PAD_Y + idx * LEGEND_ROW_HEIGHT + LEGEND_ROW_HEIGHT / 2
  }));
  return { rect, sampleStartX, sampleEndX, labelX, items };
}

function expandGroupsAroundInternalEdges(
  groups: readonly PlacedGroup[],
  boxes: ReadonlyMap<NodeId, PlacedBox>,
  edges: readonly RoutedEdge[]
): PlacedGroup[] {
  const pad = 16;
  return groups.map((group) => {
    let minX = group.rect.x;
    let maxX = group.rect.x + group.rect.width;
    let maxY = group.rect.y + group.rect.height;

    for (const edge of edges) {
      const src = boxes.get(edge.def.from);
      const tgt = boxes.get(edge.def.to);
      if (!src || !tgt || src.groupId !== group.id || tgt.groupId !== group.id) {
        continue;
      }
      for (const pt of edge.points) {
        if (pt.x - pad < minX) minX = pt.x - pad;
        if (pt.x + pad > maxX) maxX = pt.x + pad;
        if (pt.y + pad > maxY) maxY = pt.y + pad;
      }
      if (edge.label) {
        const lr = edge.label.rect;
        if (lr.x - pad < minX) minX = lr.x - pad;
        if (lr.x + lr.width + pad > maxX) maxX = lr.x + lr.width + pad;
        if (lr.y + lr.height + pad > maxY) maxY = lr.y + lr.height + pad;
      }
    }

    return {
      ...group,
      rect: {
        x: minX,
        y: group.rect.y,
        width: maxX - minX,
        height: maxY - group.rect.y
      }
    };
  });
}

function includeRectInBounds(bounds: BoundsAccumulator, rect: Rect): void {
  if (rect.x < bounds.minX) bounds.minX = rect.x;
  if (rect.y < bounds.minY) bounds.minY = rect.y;
  if (rect.x + rect.width > bounds.maxX) bounds.maxX = rect.x + rect.width;
  if (rect.y + rect.height > bounds.maxY) bounds.maxY = rect.y + rect.height;
}

export function routeDiagram(
  doc: DiagramDocument,
  layout: LayoutResult
): RoutedDiagram {
  const allBoxes = [...layout.boxes.values()];
  const boxRects = allBoxes.map((b) => b.rect);
  const groupById = new Map<GroupId, PlacedGroup>();
  const groupTitleRects: Rect[] = [];
  for (const g of layout.groups) {
    groupById.set(g.id, g);
    const titleW = Math.ceil(measureLineWidth(g.title, GROUP_TITLE_FONT_SIZE)) + 16;
    groupTitleRects.push({
      x: rectCenterX(g.rect) - titleW / 2,
      y: g.rect.y + 4,
      width: titleW,
      height: 24
    });
  }

  const assignments = assignPorts(doc.edges, layout.boxes);
  const stubPairs = assignments.map((a) => ({
    sourceStub: computePortStub(a.sourcePoint, a.sourceSide, allBoxes, a.edge.from),
    targetStub: computePortStub(a.targetPoint, a.targetSide, allBoxes, a.edge.to)
  }));

  const grid = buildRoutingGrid(allBoxes, layout.groups, stubPairs, layout.contentBounds);
  const strictObstacles = boxRects.map((r) => inflateRect(r, BOX_CLEARANCE));
  const tightObstacles = boxRects.map((r) => inflateRect(r, 1));
  const paddedBoxRects = boxRects.map((r) => inflateRect(r, 4));

  const routeOrder = assignments
    .map((a, idx) => ({
      idx,
      dist:
        Math.abs(a.sourcePoint.x - a.targetPoint.x) +
        Math.abs(a.sourcePoint.y - a.targetPoint.y)
    }))
    .sort((a, b) => a.dist - b.dist || a.idx - b.idx);

  const rawPolylines: Point[][] = new Array<Point[]>(assignments.length);
  const routedSegments: Segment[] = [];

  for (const entry of routeOrder) {
    const a = assignments[entry.idx];
    const stubs = stubPairs[entry.idx];
    if (!a || !stubs) {
      continue;
    }

    if (a.edge.from === a.edge.to) {
      const box = layout.boxes.get(a.edge.from);
      if (box) {
        const loopRight = box.rect.x + box.rect.width + 26;
        const topY = box.rect.y + box.rect.height * 0.3;
        const botY = box.rect.y + box.rect.height * 0.7;
        const loopPts: Point[] = [
          { x: box.rect.x + box.rect.width, y: topY },
          { x: loopRight, y: topY },
          { x: loopRight, y: botY },
          { x: box.rect.x + box.rect.width, y: botY }
        ];
        rawPolylines[entry.idx] = loopPts;
        routedSegments.push(...segmentsFromPoints(loopPts));
      }
      continue;
    }

    const sourceBox = layout.boxes.get(a.edge.from);
    const targetBox = layout.boxes.get(a.edge.to);
    const sharedGroupRect =
      sourceBox?.groupId !== undefined && sourceBox.groupId === targetBox?.groupId
        ? groupById.get(sourceBox.groupId)?.rect
        : undefined;

    const unrelatedGroupRects = layout.groups
      .filter((g) => {
        const containsSource =
          sourceBox !== undefined &&
          isPointInsideRect(rectCenterX(sourceBox.rect), rectCenterY(sourceBox.rect), g.rect);
        const containsTarget =
          targetBox !== undefined &&
          isPointInsideRect(rectCenterX(targetBox.rect), rectCenterY(targetBox.rect), g.rect);
        return !containsSource && !containsTarget;
      })
      .map((g) => g.rect);

    const penalties: RoutePenalties = {
      sharedGroupRect,
      unrelatedGroupRects,
      groupTitleRects
    };

    const startHoriz = a.sourceSide === "left" || a.sourceSide === "right";
    const endHoriz = a.targetSide === "left" || a.targetSide === "right";
    const tryRoute = (obstacles: readonly Rect[]): Point[] | null =>
      findOrthogonalPath(
        grid,
        stubs.sourceStub,
        stubs.targetStub,
        startHoriz,
        endHoriz,
        obstacles,
        routedSegments,
        penalties
      );

    const midPath = tryRoute(strictObstacles) ?? tryRoute(tightObstacles);
    const fullPts = midPath
      ? [a.sourcePoint, stubs.sourceStub, ...midPath, stubs.targetStub, a.targetPoint]
      : [
          a.sourcePoint,
          stubs.sourceStub,
          { x: stubs.targetStub.x, y: stubs.sourceStub.y },
          stubs.targetStub,
          a.targetPoint
        ];
    const simplified = simplifyPolyline(fullPts);
    rawPolylines[entry.idx] = simplified;
    routedSegments.push(...segmentsFromPoints(simplified));
  }

  separateOverlappingLanes(rawPolylines, assignments, paddedBoxRects);
  spreadParallelLabeledEdges(rawPolylines, assignments, paddedBoxRects);

  const finalPolylines = rawPolylines.map((pts) => simplifyPolyline(pts ?? []));
  const edgeSegmentsList = finalPolylines.map((pts) => segmentsFromPoints(pts));
  const placedLabelRects: Rect[] = [];

  const routedEdges: RoutedEdge[] = assignments.map((a, idx) => {
    const pts = finalPolylines[idx] ?? [a.sourcePoint, a.targetPoint];
    if (a.edge.label === undefined || a.edge.label.length === 0) {
      return { def: a.edge, points: pts };
    }
    const placed = placeEdgeLabel(
      a.edge.label,
      pts[0] ?? a.sourcePoint,
      boxRects,
      groupTitleRects,
      placedLabelRects,
      edgeSegmentsList,
      idx
    );
    placedLabelRects.push(placed.rect);
    return { def: a.edge, points: pts, label: placed };
  });

  const fittedGroups = expandGroupsAroundInternalEdges(
    layout.groups,
    layout.boxes,
    routedEdges
  );

  const bounds: BoundsAccumulator = {
    minX: layout.contentBounds.x,
    minY: layout.contentBounds.y,
    maxX: layout.contentBounds.x + layout.contentBounds.width,
    maxY: layout.contentBounds.y + layout.contentBounds.height
  };

  for (const r of boxRects) {
    includeRectInBounds(bounds, r);
  }
  for (const g of fittedGroups) {
    includeRectInBounds(bounds, g.rect);
  }
  for (const edge of routedEdges) {
    for (const pt of edge.points) {
      if (pt.x < bounds.minX) bounds.minX = pt.x;
      if (pt.y < bounds.minY) bounds.minY = pt.y;
      if (pt.x > bounds.maxX) bounds.maxX = pt.x;
      if (pt.y > bounds.maxY) bounds.maxY = pt.y;
    }
    if (edge.label) {
      includeRectInBounds(bounds, edge.label.rect);
    }
  }

  const legend = placeLegend(doc.legend, {
    x: bounds.minX,
    y: bounds.minY,
    width: bounds.maxX - bounds.minX,
    height: bounds.maxY - bounds.minY
  });
  if (legend) {
    includeRectInBounds(bounds, legend.rect);
  }

  const pad = doc.config.padding;
  return {
    config: doc.config,
    layout: { ...layout, groups: fittedGroups },
    edges: routedEdges,
    ...(legend !== undefined ? { legend } : {}),
    viewBox: {
      x: Math.floor(bounds.minX - pad),
      y: Math.floor(bounds.minY - pad),
      width: Math.ceil(bounds.maxX - bounds.minX + pad * 2),
      height: Math.ceil(bounds.maxY - bounds.minY + pad * 2)
    }
  };
}
