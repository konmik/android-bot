import { AvoidLib } from "libavoid-js";
import {
  GROUP_TITLE_FONT_SIZE,
  LEGEND_FONT_SIZE,
  measureEdgeLabelBox,
  measureLineWidth
} from "./measure.js";
import type {
  DiagramDocument,
  EdgeDefinition,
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
const BOX_CLEARANCE = 6;
const LANE_SPACING = 12;
const LEGEND_ROW_HEIGHT = 28;
const LEGEND_PAD_X = 14;
const LEGEND_PAD_Y = 12;
const LEGEND_SAMPLE_WIDTH = 56;
const LEGEND_SAMPLE_GAP = 12;

await AvoidLib.load();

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

function rectCenterX(rect: Rect): number {
  return rect.x + rect.width / 2;
}

function rectCenterY(rect: Rect): number {
  return rect.y + rect.height / 2;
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
        ? { sourceSide: "right" as const, targetSide: "bottom" as const }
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

function routeConnections(
  doc: DiagramDocument,
  layout: LayoutResult,
  groupTitleRects: readonly Rect[]
): readonly { readonly def: EdgeDefinition; readonly points: readonly Point[] }[] {
  const avoid = AvoidLib.getInstance();
  const router = new avoid.Router(avoid.RouterFlag.OrthogonalRouting);
  try {
    router.setRoutingParameter(avoid.RoutingParameter.shapeBufferDistance, BOX_CLEARANCE);
    router.setRoutingParameter(avoid.RoutingParameter.idealNudgingDistance, LANE_SPACING);
    router.setRoutingParameter(avoid.RoutingParameter.segmentPenalty, 40);
    router.setRoutingParameter(avoid.RoutingParameter.crossingPenalty, 250);
    router.setRoutingParameter(avoid.RoutingParameter.fixedSharedPathPenalty, 10000);
    router.setRoutingOption(avoid.RoutingOption.nudgeOrthogonalSegmentsConnectedToShapes, true);
    router.setRoutingOption(avoid.RoutingOption.nudgeOrthogonalTouchingColinearSegments, true);
    router.setRoutingOption(avoid.RoutingOption.nudgeSharedPathsWithCommonEndPoint, true);
    router.setRoutingOption(avoid.RoutingOption.penaliseOrthogonalSharedPathsAtConnEnds, true);
    const directions = {
      top: avoid.ConnDirFlag.ConnDirUp,
      bottom: avoid.ConnDirFlag.ConnDirDown,
      left: avoid.ConnDirFlag.ConnDirLeft,
      right: avoid.ConnDirFlag.ConnDirRight
    };
    const shapes = new Map([...layout.boxes.values()].map((box) => [box.id, router.addShape(box.rect)]));
    for (const rect of groupTitleRects) {
      router.addShape(rect);
    }
    const connections = assignPorts(doc.edges, layout.boxes).map((assignment, index) => {
      const source = shapes.get(assignment.edge.from)!;
      const target = shapes.get(assignment.edge.to)!;
      const sourceRect = layout.boxes.get(assignment.edge.from)!.rect;
      const targetRect = layout.boxes.get(assignment.edge.to)!.rect;
      const sourcePin = index * 2 + 1;
      const targetPin = index * 2 + 2;
      source.addPin({
        classId: sourcePin,
        x: assignment.sourcePoint.x - sourceRect.x,
        y: assignment.sourcePoint.y - sourceRect.y,
        proportional: false,
        directions: directions[assignment.sourceSide]
      });
      target.addPin({
        classId: targetPin,
        x: assignment.targetPoint.x - targetRect.x,
        y: assignment.targetPoint.y - targetRect.y,
        proportional: false,
        directions: directions[assignment.targetSide]
      });
      const connector = router.addConnector({ shape: source, pin: sourcePin }, { shape: target, pin: targetPin });
      if (assignment.edge.from === assignment.edge.to) {
        connector.setRoutingCheckpoints([{
          x: sourceRect.x + sourceRect.width + BOX_CLEARANCE + LANE_SPACING,
          y: rectCenterY(sourceRect)
        }]);
      }
      return {
        def: assignment.edge,
        connector
      };
    });
    router.processTransaction();
    return connections.map(({ def, connector }) => {
      const points = connector.displayRoute().map(({ x, y }) => ({ x, y }));
      if (!connector.hasValidRoute() || connector.hasCrossingObstacles() || points.length < 2) {
        throw new Error(`libavoid could not route ${def.from} to ${def.to} without crossing a box`);
      }
      return { def, points };
    });
  } finally {
    router.delete();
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
  const maxSegLen = segs.reduce((max, seg) => Math.max(max, seg.len), 1);

  for (const seg of segs) {
    for (const t of fractions) {
      const baseX = seg.x1 + (seg.x2 - seg.x1) * t;
      const baseY = seg.y1 + (seg.y2 - seg.y1) * t;
      const dimension = seg.horizontal ? height : width;
      const lateralShifts = [0, 12, -12, 24, -24, 38, -38, dimension + 12, -dimension - 12];
      for (const rect of placedLabels) {
        if (seg.horizontal) {
          lateralShifts.push(rect.y - height / 2 - 8 - baseY, rect.y + rect.height + height / 2 + 8 - baseY);
        } else {
          lateralShifts.push(rect.x - width / 2 - 8 - baseX, rect.x + rect.width + width / 2 + 8 - baseX);
        }
      }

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
  const boxRects = [...layout.boxes.values()].map((box) => box.rect);
  const groupTitleRects = layout.groups.map((group) => {
    const width = Math.ceil(measureLineWidth(group.title, GROUP_TITLE_FONT_SIZE)) + 14;
    return { x: rectCenterX(group.rect) - width / 2, y: group.rect.y + 7, width, height: 22 };
  });
  const connections = routeConnections(doc, layout, groupTitleRects);
  const edgeSegmentsList = connections.map((connection) => segmentsFromPoints(connection.points));
  const placedLabelRects: Rect[] = [];
  const routedEdges: RoutedEdge[] = connections.map(({ def, points }, index) => {
    if (def.label === undefined || def.label.length === 0) {
      return { def, points };
    }
    const label = placeEdgeLabel(
      def.label, points[0]!, boxRects, groupTitleRects, placedLabelRects, edgeSegmentsList, index
    );
    placedLabelRects.push(label.rect);
    return { def, points, label };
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
