import Yoga, {
  Align,
  Direction,
  Edge,
  FlexDirection as YogaFlexDirection,
  Justify,
  type Node as YogaNode
} from "yoga-layout";
import {
  BOX_FONT_SIZE,
  GROUP_TITLE_FONT_SIZE,
  measureEdgeLabelBox,
  measureLineWidth,
  measureWrappedText
} from "./measure.js";
import { choosePortSides } from "./router.js";
import type {
  BoxItem,
  ContainerItem,
  DiagramDocument,
  EdgeDefinition,
  FlexAlign,
  FlexDirection,
  FlexJustify,
  GroupId,
  GroupItem,
  LayoutItem,
  LayoutResult,
  MeasuredText,
  NodeId,
  PlacedBox,
  PlacedGroup,
  PortSide,
  Rect,
  SpacerItem
} from "./types.js";

const BOX_WRAP_WIDTH = 148;
const BOX_PAD_X = 16;
const BOX_PAD_Y = 12;
const BOX_MIN_WIDTH = 152;
const BOX_MIN_HEIGHT = 48;

const GROUP_TITLE_HEIGHT = 30;

const PORT_CORNER_MARGIN = 12;
const PORT_MIN_SPACING = 22;

const MIN_UNCONNECTED_COL_GAP = 28;
const PLAIN_STRAIGHT_COL_GAP = 36;
const PLAIN_MULTI_COL_GAP = 44;
const MIN_UNCONNECTED_ROW_GAP = 36;
const PLAIN_ROW_EDGE_GAP = 44;

const YOGA_ALIGN: Readonly<Record<FlexAlign, Align>> = {
  start: Align.FlexStart,
  center: Align.Center,
  end: Align.FlexEnd,
  stretch: Align.Stretch
};

const YOGA_JUSTIFY: Readonly<Record<FlexJustify, Justify>> = {
  start: Justify.FlexStart,
  center: Justify.Center,
  end: Justify.FlexEnd,
  "space-between": Justify.SpaceBetween,
  "space-around": Justify.SpaceAround,
  "space-evenly": Justify.SpaceEvenly
};

type YogaLayoutNode =
  | {
      readonly kind: "box";
      readonly item: BoxItem;
      readonly yoga: YogaNode;
      readonly text: MeasuredText;
      readonly boxIds: ReadonlySet<NodeId>;
    }
  | {
      readonly kind: "spacer";
      readonly item: SpacerItem;
      readonly yoga: YogaNode;
      readonly boxIds: ReadonlySet<NodeId>;
    }
  | {
      readonly kind: "container";
      readonly item: ContainerItem;
      readonly yoga: YogaNode;
      readonly children: readonly YogaLayoutNode[];
      readonly boxIds: ReadonlySet<NodeId>;
    }
  | {
      readonly kind: "group";
      readonly item: GroupItem;
      readonly yoga: YogaNode;
      readonly children: readonly YogaLayoutNode[];
      readonly boxIds: ReadonlySet<NodeId>;
    };

function unionBoxIds(nodes: readonly YogaLayoutNode[]): Set<NodeId> {
  const result = new Set<NodeId>();
  for (const node of nodes) {
    for (const id of node.boxIds) {
      result.add(id);
    }
  }
  return result;
}

function measureMaxEdgeLabelSize(
  edges: readonly EdgeDefinition[],
  dimension: "width" | "height"
): number {
  let maxVal = 0;
  for (const edge of edges) {
    if (edge.label !== undefined && edge.label.length > 0) {
      const val = measureEdgeLabelBox(edge.label)[dimension];
      if (val > maxVal) {
        maxVal = val;
      }
    }
  }
  return maxVal;
}

function hasEscapingLowerChildEdge(
  node: YogaLayoutNode,
  containerBoxIds: ReadonlySet<NodeId>,
  edges: readonly EdgeDefinition[]
): boolean {
  if (
    (node.kind !== "container" && node.kind !== "group") ||
    node.item.direction !== "column" ||
    node.children.length < 2
  ) {
    return false;
  }
  const lowerIds = unionBoxIds(node.children.slice(1));
  return edges.some((edge) => {
    const fromLower = lowerIds.has(edge.from);
    const toLower = lowerIds.has(edge.to);
    const fromOutside = !containerBoxIds.has(edge.from);
    const toOutside = !containerBoxIds.has(edge.to);
    return (fromLower && toOutside) || (toLower && fromOutside);
  });
}

function computeSiblingGap(
  children: readonly YogaLayoutNode[],
  prev: YogaLayoutNode,
  next: YogaLayoutNode,
  splitIndex: number,
  direction: FlexDirection,
  containerBoxIds: ReadonlySet<NodeId>,
  edges: readonly EdgeDefinition[]
): number {
  const earlierIds = unionBoxIds(children.slice(0, splitIndex + 1));
  const laterIds = unionBoxIds(children.slice(splitIndex + 1));

  const directEdges: EdgeDefinition[] = [];
  let hasPassThrough = false;
  for (const edge of edges) {
    const direct =
      (prev.boxIds.has(edge.from) && next.boxIds.has(edge.to)) ||
      (prev.boxIds.has(edge.to) && next.boxIds.has(edge.from));
    if (direct) {
      directEdges.push(edge);
      continue;
    }
    if (
      (earlierIds.has(edge.from) && laterIds.has(edge.to)) ||
      (earlierIds.has(edge.to) && laterIds.has(edge.from))
    ) {
      hasPassThrough = true;
    }
  }

  if (direction === "column") {
    const maxLabelH = measureMaxEdgeLabelSize(directEdges, "height");
    const bothGroups = prev.kind === "group" && next.kind === "group";
    const bothBoxes = prev.kind === "box" && next.kind === "box";

    if (bothGroups) {
      if (maxLabelH > 0) {
        return Math.max(52, maxLabelH + 34);
      }
      return directEdges.length > 0 || hasPassThrough
        ? 44
        : MIN_UNCONNECTED_COL_GAP;
    }
    if (maxLabelH > 0) {
      const bendExtra = bothBoxes ? 0 : directEdges.length >= 4 ? 22 : 12;
      return Math.max(52, maxLabelH + 40 + bendExtra);
    }
    if (directEdges.length > 0) {
      if (bothBoxes) {
        return directEdges.length === 1
          ? PLAIN_STRAIGHT_COL_GAP
          : PLAIN_MULTI_COL_GAP;
      }
      return 34 + Math.min(3, directEdges.length) * 12;
    }
    return hasPassThrough ? 44 : MIN_UNCONNECTED_COL_GAP;
  }

  const maxDirectLabelW = measureMaxEdgeLabelSize(directEdges, "width");
  const directNeed =
    maxDirectLabelW > 0
      ? maxDirectLabelW + 44
      : directEdges.length > 0
        ? PLAIN_ROW_EDGE_GAP
        : 0;

  const internalEdges = edges.filter(
    (edge) => prev.boxIds.has(edge.from) && prev.boxIds.has(edge.to)
  );
  const prevInternalLabelW = measureMaxEdgeLabelSize(internalEdges, "width");
  const overhangRight = Math.max(0, Math.ceil(prevInternalLabelW / 2 - 26));
  const corridorNeed = hasEscapingLowerChildEdge(prev, containerBoxIds, edges)
    ? 30
    : 0;

  return Math.max(
    MIN_UNCONNECTED_ROW_GAP,
    directNeed,
    overhangRight + 24,
    MIN_UNCONNECTED_ROW_GAP + corridorNeed
  );
}

function createYogaTree(
  item: LayoutItem,
  extraMinWidths: ReadonlyMap<NodeId, number>,
  edges: readonly EdgeDefinition[]
): YogaLayoutNode {
  const yoga = Yoga.Node.create();
  if (item.grow > 0) {
    yoga.setFlexGrow(item.grow);
  }

  switch (item.kind) {
    case "box": {
      const text = measureWrappedText(item.label, BOX_FONT_SIZE, BOX_WRAP_WIDTH);
      const minW = Math.max(
        BOX_MIN_WIDTH,
        Math.ceil(text.width + BOX_PAD_X * 2),
        item.minWidth ?? 0,
        extraMinWidths.get(item.id) ?? 0
      );
      const minH = Math.max(
        BOX_MIN_HEIGHT,
        Math.ceil(text.height + BOX_PAD_Y * 2),
        item.minHeight ?? 0
      );
      yoga.setMinWidth(minW);
      yoga.setMinHeight(minH);
      return {
        kind: "box",
        item,
        yoga,
        text,
        boxIds: new Set<NodeId>([item.id])
      };
    }
    case "spacer": {
      yoga.setMinWidth(item.width);
      yoga.setMinHeight(item.height);
      return {
        kind: "spacer",
        item,
        yoga,
        boxIds: new Set<NodeId>()
      };
    }
    case "container":
    case "group": {
      yoga.setFlexDirection(
        item.direction === "row"
          ? YogaFlexDirection.Row
          : YogaFlexDirection.Column
      );
      yoga.setAlignItems(YOGA_ALIGN[item.align]);
      yoga.setJustifyContent(YOGA_JUSTIFY[item.justify]);

      if (item.kind === "group") {
        yoga.setPadding(Edge.Top, item.padding + GROUP_TITLE_HEIGHT);
        yoga.setPadding(Edge.Right, item.padding);
        yoga.setPadding(Edge.Bottom, item.padding);
        yoga.setPadding(Edge.Left, item.padding);
        const titleWidth = Math.ceil(
          measureLineWidth(item.title, GROUP_TITLE_FONT_SIZE)
        );
        yoga.setMinWidth(titleWidth + item.padding * 2);
      } else if (item.padding > 0) {
        yoga.setPadding(Edge.All, item.padding);
      }

      const builtChildren = item.children.map((child) =>
        createYogaTree(child, extraMinWidths, edges)
      );
      const boxIds = unionBoxIds(builtChildren);
      const spacingEdge = item.direction === "row" ? Edge.Left : Edge.Top;

      for (const [i, child] of builtChildren.entries()) {
        if (i > 0) {
          const prev = builtChildren[i - 1];
          if (prev) {
            const spacing = computeSiblingGap(
              builtChildren,
              prev,
              child,
              i - 1,
              item.direction,
              boxIds,
              edges
            );
            child.yoga.setMargin(spacingEdge, spacing);
          }
        }
        yoga.insertChild(child.yoga, i);
      }

      return item.kind === "group"
        ? { kind: "group", item, yoga, children: builtChildren, boxIds }
        : { kind: "container", item, yoga, children: builtChildren, boxIds };
    }
    default: {
      const _exhaustive: never = item;
      return _exhaustive;
    }
  }
}

interface PlacedGroupWithDepth {
  readonly group: PlacedGroup;
  readonly depth: number;
}

function extractPlacedItems(
  node: YogaLayoutNode,
  offsetX: number,
  offsetY: number,
  depth: number,
  currentGroupId: GroupId | undefined,
  boxes: Map<NodeId, PlacedBox>,
  groups: PlacedGroupWithDepth[]
): void {
  const x = offsetX + node.yoga.getComputedLeft();
  const y = offsetY + node.yoga.getComputedTop();
  const rect: Rect = {
    x,
    y,
    width: node.yoga.getComputedWidth(),
    height: node.yoga.getComputedHeight()
  };

  switch (node.kind) {
    case "spacer":
      return;
    case "box":
      boxes.set(node.item.id, {
        id: node.item.id,
        shape: node.item.shape,
        rect,
        text: node.text,
        ...(currentGroupId !== undefined ? { groupId: currentGroupId } : {})
      });
      return;
    case "container":
      for (const child of node.children) {
        extractPlacedItems(child, x, y, depth, currentGroupId, boxes, groups);
      }
      return;
    case "group":
      groups.push({
        group: { id: node.item.id, title: node.item.title, rect },
        depth
      });
      for (const child of node.children) {
        extractPlacedItems(child, x, y, depth + 1, node.item.id, boxes, groups);
      }
      return;
    default: {
      const _exhaustive: never = node;
      return _exhaustive;
    }
  }
}

function computeMultiPortMinWidths(
  boxes: ReadonlyMap<NodeId, PlacedBox>,
  edges: readonly EdgeDefinition[]
): Map<NodeId, number> {
  const topCounts = new Map<NodeId, number>();
  const bottomCounts = new Map<NodeId, number>();
  const recordSide = (id: NodeId, side: PortSide): void => {
    if (side === "top") {
      topCounts.set(id, (topCounts.get(id) ?? 0) + 1);
    } else if (side === "bottom") {
      bottomCounts.set(id, (bottomCounts.get(id) ?? 0) + 1);
    }
  };

  for (const edge of edges) {
    if (edge.from === edge.to) {
      continue;
    }
    const source = boxes.get(edge.from);
    const target = boxes.get(edge.to);
    if (!source || !target) {
      continue;
    }
    const { sourceSide, targetSide } = choosePortSides(source.rect, target.rect);
    recordSide(edge.from, sourceSide);
    recordSide(edge.to, targetSide);
  }

  const widths = new Map<NodeId, number>();
  for (const [id, box] of boxes) {
    const maxHorizontalPorts = Math.max(
      topCounts.get(id) ?? 0,
      bottomCounts.get(id) ?? 0
    );
    if (maxHorizontalPorts >= 3) {
      const needed =
        PORT_CORNER_MARGIN * 2 + (maxHorizontalPorts + 1) * PORT_MIN_SPACING;
      if (needed > box.rect.width) {
        widths.set(id, needed);
      }
    }
  }
  return widths;
}

function computeYogaLayout(
  doc: DiagramDocument,
  extraMinWidths: ReadonlyMap<NodeId, number>
): LayoutResult {
  const rootNode = createYogaTree(doc.root, extraMinWidths, doc.edges);
  try {
    rootNode.yoga.calculateLayout(undefined, undefined, Direction.LTR);

    const boxes = new Map<NodeId, PlacedBox>();
    const groupsWithDepth: PlacedGroupWithDepth[] = [];

    extractPlacedItems(
      rootNode,
      doc.config.padding,
      doc.config.padding,
      0,
      undefined,
      boxes,
      groupsWithDepth
    );
    groupsWithDepth.sort((a, b) => a.depth - b.depth);

    return {
      boxes,
      groups: groupsWithDepth.map((entry) => entry.group),
      contentBounds: {
        x: doc.config.padding,
        y: doc.config.padding,
        width: rootNode.yoga.getComputedWidth(),
        height: rootNode.yoga.getComputedHeight()
      }
    };
  } finally {
    rootNode.yoga.freeRecursive();
  }
}

export function layoutDiagram(doc: DiagramDocument): LayoutResult {
  const initial = computeYogaLayout(doc, new Map());
  const multiPortWidths = computeMultiPortMinWidths(initial.boxes, doc.edges);
  return multiPortWidths.size === 0
    ? initial
    : computeYogaLayout(doc, multiPortWidths);
}
