import {
  DaisymaidParseError,
  isGroupId,
  isNodeId,
  type BoxItem,
  type BoxShape,
  type ContainerItem,
  type DiagramConfig,
  type DiagramDocument,
  type EdgeAppearance,
  type EdgeDefinition,
  type FlexAlign,
  type FlexDirection,
  type FlexJustify,
  type GroupId,
  type GroupItem,
  type LayoutItem,
  type LegendItem,
  type NodeId,
  type SpacerItem,
  type ThemeName
} from "./types.js";

const DEFAULT_GROUP_PADDING = 28;
const DEFAULT_DIAGRAM_PADDING = 24;
const DEFAULT_CORNER_RADIUS = 12;

const ID_SOURCE = "[A-Za-z_][A-Za-z0-9_-]*";
const OP_SOURCE = "(<-->|-->|---|<-\\.->|-\\.->|-\\.-|<==>|==>|===)";

const INVISIBLE_EDGE_RE = new RegExp(`^${ID_SOURCE}\\s*~~~`);
const PIPE_EDGE_RE = new RegExp(
  `^(${ID_SOURCE})\\s*${OP_SOURCE}\\s*(?:\\|([^|]*)\\|)?\\s*(${ID_SOURCE})$`
);
const INLINE_EDGE_RE = new RegExp(
  `^(${ID_SOURCE})\\s*(?:--|-\\.|==)\\s*(.+?)\\s*${OP_SOURCE}\\s*(${ID_SOURCE})$`
);
const LEGEND_RE = new RegExp(`^${OP_SOURCE}\\s*(?:\\|([^|]*)\\|)?\\s*(.+)$`);
const SHAPED_BOX_RE = new RegExp(
  `^(${ID_SOURCE})\\s*(\\[(?:"[^"]*"|'[^']*'|[^\\]]*)\\]|\\((?:"[^"]*"|'[^']*'|[^)]*)\\))(.*)$`
);
const BARE_BOX_RE = new RegExp(`^(${ID_SOURCE})(?:\\s+(.*))?$`);
const SUBGRAPH_RE = new RegExp(
  `^subgraph\\s+(${ID_SOURCE})(?:\\s*\\[(?:"([^"]*)"|'([^']*)'|([^\\]]*))\\])?(?:\\s+(row|column|col))?(.*)$`
);
const FRONTMATTER_ENTRY_RE = new RegExp(`^(${ID_SOURCE})\\s*:\\s*(.+)$`);

type OpenBlock =
  | {
      readonly kind: "layout";
      readonly item: ContainerItem | GroupItem;
      readonly children: LayoutItem[];
      readonly openLine: number;
    }
  | { readonly kind: "legend"; readonly openLine: number };

interface PendingEdge extends EdgeAppearance {
  readonly line: number;
  readonly from: NodeId;
  readonly to: NodeId;
  readonly label?: string;
}

const EDGE_OPERATORS: Readonly<Record<string, EdgeAppearance>> = {
  "<-->": { style: "solid", startArrow: "point", endArrow: "point" },
  "-->": { style: "solid", startArrow: "none", endArrow: "point" },
  "---": { style: "solid", startArrow: "none", endArrow: "none" },
  "<-.->": { style: "dashed", startArrow: "point", endArrow: "point" },
  "-.->": { style: "dashed", startArrow: "none", endArrow: "point" },
  "-.-": { style: "dashed", startArrow: "none", endArrow: "none" },
  "<==>": { style: "thick", startArrow: "point", endArrow: "point" },
  "==>": { style: "thick", startArrow: "none", endArrow: "point" },
  "===": { style: "thick", startArrow: "none", endArrow: "none" }
};

function isFlexAlign(value: string): value is FlexAlign {
  return (
    value === "start" ||
    value === "center" ||
    value === "end" ||
    value === "stretch"
  );
}

function isFlexJustify(value: string): value is FlexJustify {
  return (
    value === "start" ||
    value === "center" ||
    value === "end" ||
    value === "space-between" ||
    value === "space-around" ||
    value === "space-evenly"
  );
}

function isThemeName(value: string): value is ThemeName {
  return value === "dark" || value === "light";
}

function trimAndUnquote(raw: string): string {
  const trimmed = raw.trim();
  if (
    trimmed.length >= 2 &&
    ((trimmed.startsWith("\"") && trimmed.endsWith("\"")) ||
      (trimmed.startsWith("'") && trimmed.endsWith("'")))
  ) {
    return trimmed.slice(1, -1);
  }
  return trimmed;
}

function parseNonNegativeNumber(value: string, key: string, line: number): number {
  const parsed = Number(value);
  if (!Number.isFinite(parsed) || parsed < 0) {
    throw new DaisymaidParseError(line, `Invalid numeric value for ${key}: ${value}`);
  }
  return parsed;
}

function parseAttributes(
  raw: string,
  line: number
): ReadonlyMap<string, string> {
  const result = new Map<string, string>();
  const trimmed = raw.trim();
  if (trimmed.length === 0) {
    return result;
  }
  for (const token of trimmed.split(/\s+/)) {
    const eqIdx = token.indexOf("=");
    if (eqIdx <= 0 || eqIdx === token.length - 1) {
      throw new DaisymaidParseError(line, `Unexpected attribute token: ${token}`);
    }
    result.set(token.slice(0, eqIdx), token.slice(eqIdx + 1));
  }
  return result;
}

function parseContainerOptions(
  attrs: ReadonlyMap<string, string>,
  defaultPadding: number,
  line: number
): {
  readonly align: FlexAlign;
  readonly justify: FlexJustify;
  readonly padding: number;
  readonly grow: number;
} {
  let align: FlexAlign = "center";
  let justify: FlexJustify = "start";
  let padding = defaultPadding;
  let grow = 0;

  for (const [key, val] of attrs) {
    if (key === "align") {
      if (!isFlexAlign(val)) {
        throw new DaisymaidParseError(line, `Invalid align value: ${val}`);
      }
      align = val;
    } else if (key === "justify") {
      if (!isFlexJustify(val)) {
        throw new DaisymaidParseError(line, `Invalid justify value: ${val}`);
      }
      justify = val;
    } else if (key === "padding") {
      padding = parseNonNegativeNumber(val, key, line);
    } else if (key === "grow") {
      grow = parseNonNegativeNumber(val, key, line);
    } else {
      throw new DaisymaidParseError(line, `Unknown container option: ${key}`);
    }
  }

  return { align, justify, padding, grow };
}

function parseFrontmatter(
  lines: readonly string[]
): { readonly config: DiagramConfig; readonly startIndex: number } {
  let theme: ThemeName = "dark";
  let cornerRadius = DEFAULT_CORNER_RADIUS;
  let padding = DEFAULT_DIAGRAM_PADDING;

  let firstNonEmpty = 0;
  while (firstNonEmpty < lines.length && lines[firstNonEmpty]?.trim() === "") {
    firstNonEmpty++;
  }

  if (lines[firstNonEmpty]?.trim() !== "---") {
    return {
      config: { theme, cornerRadius, padding },
      startIndex: 0
    };
  }

  let endIdx = -1;
  for (let i = firstNonEmpty + 1; i < lines.length; i++) {
    if (lines[i]?.trim() === "---") {
      endIdx = i;
      break;
    }
  }

  if (endIdx === -1) {
    throw new DaisymaidParseError(firstNonEmpty + 1, "Unclosed frontmatter block");
  }

  for (let i = firstNonEmpty + 1; i < endIdx; i++) {
    const trimmed = (lines[i] ?? "").trim();
    if (trimmed.length === 0 || trimmed.startsWith("#")) {
      continue;
    }
    const match = FRONTMATTER_ENTRY_RE.exec(trimmed);
    if (!match) {
      continue;
    }
    const key = match[1];
    const value = trimAndUnquote(match[2] ?? "");
    if (key === "theme") {
      if (!isThemeName(value)) {
        throw new DaisymaidParseError(i + 1, `Unsupported theme: ${value}`);
      }
      theme = value;
    } else if (key === "cornerRadius") {
      cornerRadius = parseNonNegativeNumber(value, key, i + 1);
    } else if (key === "padding") {
      padding = parseNonNegativeNumber(value, key, i + 1);
    }
  }

  return {
    config: { theme, cornerRadius, padding },
    startIndex: endIdx + 1
  };
}

type ParsedEdgeLine = PendingEdge | "invisible" | null;

function parseEdgeLine(
  lineText: string,
  lineNumber: number
): ParsedEdgeLine {
  if (INVISIBLE_EDGE_RE.test(lineText)) {
    return "invisible";
  }

  let fromRaw: string;
  let toRaw: string;
  let op: string;
  let label: string | undefined;

  const pipeMatch = PIPE_EDGE_RE.exec(lineText);
  if (pipeMatch) {
    fromRaw = pipeMatch[1] ?? "";
    op = pipeMatch[2] ?? "";
    label = pipeMatch[3] !== undefined ? trimAndUnquote(pipeMatch[3]) : undefined;
    toRaw = pipeMatch[4] ?? "";
  } else {
    const inlineMatch = INLINE_EDGE_RE.exec(lineText);
    if (!inlineMatch) {
      return null;
    }
    fromRaw = inlineMatch[1] ?? "";
    label = trimAndUnquote(inlineMatch[2] ?? "");
    op = inlineMatch[3] ?? "";
    toRaw = inlineMatch[4] ?? "";
  }

  const spec = EDGE_OPERATORS[op];
  if (!spec) {
    throw new DaisymaidParseError(lineNumber, `Unsupported arrow operator: ${op}`);
  }
  if (!isNodeId(fromRaw) || !isNodeId(toRaw)) {
    return null;
  }
  return {
    line: lineNumber,
    from: fromRaw,
    to: toRaw,
    ...spec,
    ...(label !== undefined && label.length > 0 ? { label } : {})
  };
}

function parseLegendLine(lineText: string, lineNumber: number): LegendItem {
  const match = LEGEND_RE.exec(lineText);
  if (!match) {
    throw new DaisymaidParseError(lineNumber, `Invalid legend entry: ${lineText}`);
  }
  const op = match[1] ?? "";
  const edgeLabelRaw = match[2];
  const label = trimAndUnquote(match[3] ?? "");
  const spec = EDGE_OPERATORS[op];
  if (!spec) {
    throw new DaisymaidParseError(lineNumber, `Unsupported legend arrow operator: ${op}`);
  }
  if (label.length === 0) {
    throw new DaisymaidParseError(lineNumber, "Legend entry label cannot be empty");
  }
  const edgeLabel =
    edgeLabelRaw !== undefined ? trimAndUnquote(edgeLabelRaw) : undefined;
  return {
    label,
    ...spec,
    ...(edgeLabel !== undefined && edgeLabel.length > 0 ? { edgeLabel } : {})
  };
}

function parseSpacerArgs(rawArgs: string, lineNumber: number): SpacerItem {
  let width = 32;
  let height = 32;
  let grow = 0;

  const trimmed = rawArgs.trim();
  if (trimmed.length === 0) {
    return { kind: "spacer", grow, width, height };
  }

  for (const token of trimmed.split(/\s+/)) {
    if (!token.includes("=")) {
      const size = parseNonNegativeNumber(token, "spacer", lineNumber);
      width = size;
      height = size;
      continue;
    }
    const eqIdx = token.indexOf("=");
    if (eqIdx <= 0 || eqIdx === token.length - 1) {
      throw new DaisymaidParseError(lineNumber, `Unexpected attribute token: ${token}`);
    }
    const key = token.slice(0, eqIdx);
    const val = token.slice(eqIdx + 1);
    if (key === "width") {
      width = parseNonNegativeNumber(val, key, lineNumber);
    } else if (key === "height") {
      height = parseNonNegativeNumber(val, key, lineNumber);
    } else if (key === "grow") {
      grow = parseNonNegativeNumber(val, key, lineNumber);
    } else {
      throw new DaisymaidParseError(lineNumber, `Unknown spacer option: ${key}`);
    }
  }

  return { kind: "spacer", grow, width, height };
}

function parseBoxLine(lineText: string, lineNumber: number): BoxItem | null {
  let rawId: string;
  let shape: BoxShape = "rect";
  let label: string;
  let rawAttrs: string;

  const shapedMatch = SHAPED_BOX_RE.exec(lineText);
  if (shapedMatch) {
    rawId = shapedMatch[1] ?? "";
    const bracketed = shapedMatch[2] ?? "";
    shape = bracketed.startsWith("(") ? "rounded" : "rect";
    const parsedLabel = trimAndUnquote(bracketed.slice(1, -1));
    label = parsedLabel.length > 0 ? parsedLabel : rawId;
    rawAttrs = shapedMatch[3] ?? "";
  } else {
    const bareMatch = BARE_BOX_RE.exec(lineText);
    if (!bareMatch) {
      return null;
    }
    rawId = bareMatch[1] ?? "";
    label = rawId;
    rawAttrs = bareMatch[2] ?? "";
  }

  if (!isNodeId(rawId)) {
    return null;
  }

  const attrs = parseAttributes(rawAttrs, lineNumber);
  let grow = 0;
  let minWidth: number | undefined;
  let minHeight: number | undefined;
  for (const [key, val] of attrs) {
    if (key === "grow") {
      grow = parseNonNegativeNumber(val, key, lineNumber);
    } else if (key === "width") {
      minWidth = parseNonNegativeNumber(val, key, lineNumber);
    } else if (key === "height") {
      minHeight = parseNonNegativeNumber(val, key, lineNumber);
    } else {
      throw new DaisymaidParseError(lineNumber, `Unknown box option: ${key}`);
    }
  }

  return {
    kind: "box",
    id: rawId,
    label,
    shape,
    grow,
    ...(minWidth !== undefined ? { minWidth } : {}),
    ...(minHeight !== undefined ? { minHeight } : {})
  };
}

export function extractDaisymaidBlock(source: string): string | null {
  const match = /```daisymaid[ \t]*\r?\n([\s\S]*?)```/.exec(source);
  return match ? (match[1] ?? "") : null;
}

export function parseDaisymaid(source: string): DiagramDocument {
  const lines = source.replace(/\r\n/g, "\n").split("\n");
  const { config, startIndex } = parseFrontmatter(lines);

  let rootDirection: FlexDirection = "column";
  let rootOpts = parseContainerOptions(new Map(), 0, 1);

  let cursor = startIndex;
  while (cursor < lines.length) {
    const trimmed = (lines[cursor] ?? "").trim();
    if (trimmed.length === 0 || trimmed.startsWith("%%")) {
      cursor++;
      continue;
    }
    const flowchartHeader = /^(?:flowchart|graph)\s+(TB|TD|LR)\s*$/i.exec(trimmed);
    if (flowchartHeader) {
      rootDirection =
        (flowchartHeader[1] ?? "TB").toUpperCase() === "LR" ? "row" : "column";
      cursor++;
      break;
    }
    const daisyHeader = /^daisymaid(?:\s+(row|column|col))?(.*)$/.exec(trimmed);
    if (daisyHeader) {
      rootDirection = daisyHeader[1] === "row" ? "row" : "column";
      const attrs = parseAttributes(daisyHeader[2] ?? "", cursor + 1);
      rootOpts = { ...parseContainerOptions(attrs, 0, cursor + 1), grow: 0 };
      cursor++;
      break;
    }
    break;
  }

  const rootChildren: LayoutItem[] = [];
  const root: ContainerItem = {
    kind: "container",
    direction: rootDirection,
    ...rootOpts,
    children: rootChildren
  };

  const stack: OpenBlock[] = [
    { kind: "layout", item: root, children: rootChildren, openLine: 1 }
  ];
  const declaredBoxes = new Set<NodeId>();
  const declaredGroups = new Set<GroupId>();
  const pendingEdges: PendingEdge[] = [];
  const legend: LegendItem[] = [];

  for (let i = cursor; i < lines.length; i++) {
    const lineNumber = i + 1;
    const trimmed = (lines[i] ?? "").trim();
    if (trimmed.length === 0 || trimmed.startsWith("%%")) {
      continue;
    }

    const current = stack[stack.length - 1];
    if (!current) {
      throw new DaisymaidParseError(lineNumber, "Unexpected content outside root layout");
    }

    if (trimmed === "end") {
      if (stack.length <= 1) {
        throw new DaisymaidParseError(lineNumber, "Unmatched end statement");
      }
      const closed = stack.pop();
      const parent = stack[stack.length - 1];
      if (!closed || !parent || parent.kind === "legend") {
        throw new DaisymaidParseError(lineNumber, "Invalid block nesting on end");
      }
      if (closed.kind === "layout") {
        parent.children.push(closed.item);
      }
      continue;
    }

    if (current.kind === "legend") {
      legend.push(parseLegendLine(trimmed, lineNumber));
      continue;
    }

    if (trimmed === "legend") {
      stack.push({ kind: "legend", openLine: lineNumber });
      continue;
    }

    const containerMatch = /^(row|column|col)(?:\s+(.*))?$/.exec(trimmed);
    if (containerMatch) {
      const direction: FlexDirection = containerMatch[1] === "row" ? "row" : "column";
      const opts = parseContainerOptions(
        parseAttributes(containerMatch[2] ?? "", lineNumber),
        0,
        lineNumber
      );
      const children: LayoutItem[] = [];
      stack.push({
        kind: "layout",
        item: { kind: "container", direction, ...opts, children },
        children,
        openLine: lineNumber
      });
      continue;
    }

    const subgraphMatch = SUBGRAPH_RE.exec(trimmed);
    if (subgraphMatch) {
      const rawGroupId = subgraphMatch[1] ?? "";
      if (!isGroupId(rawGroupId)) {
        throw new DaisymaidParseError(lineNumber, `Invalid subgraph id: ${rawGroupId}`);
      }
      if (declaredGroups.has(rawGroupId)) {
        throw new DaisymaidParseError(lineNumber, `Duplicate subgraph id: ${rawGroupId}`);
      }
      declaredGroups.add(rawGroupId);
      const rawTitle =
        subgraphMatch[2] ?? subgraphMatch[3] ?? subgraphMatch[4] ?? rawGroupId;
      const direction: FlexDirection = subgraphMatch[5] === "row" ? "row" : "column";
      const opts = parseContainerOptions(
        parseAttributes(subgraphMatch[6] ?? "", lineNumber),
        DEFAULT_GROUP_PADDING,
        lineNumber
      );
      const children: LayoutItem[] = [];
      stack.push({
        kind: "layout",
        item: {
          kind: "group",
          id: rawGroupId,
          title: rawTitle.trim().length > 0 ? rawTitle.trim() : rawGroupId,
          direction,
          ...opts,
          children
        },
        children,
        openLine: lineNumber
      });
      continue;
    }

    const spacerMatch = /^spacer(?:\s+(.*))?$/.exec(trimmed);
    if (spacerMatch) {
      current.children.push(parseSpacerArgs(spacerMatch[1] ?? "", lineNumber));
      continue;
    }

    const edgeAttempt = parseEdgeLine(trimmed, lineNumber);
    if (edgeAttempt === "invisible") {
      continue;
    }
    if (edgeAttempt !== null) {
      pendingEdges.push(edgeAttempt);
      continue;
    }

    const box = parseBoxLine(trimmed, lineNumber);
    if (box !== null) {
      if (declaredBoxes.has(box.id)) {
        throw new DaisymaidParseError(lineNumber, `Duplicate box id: ${box.id}`);
      }
      declaredBoxes.add(box.id);
      current.children.push(box);
      continue;
    }

    throw new DaisymaidParseError(lineNumber, `Unrecognized statement: ${trimmed}`);
  }

  if (stack.length > 1) {
    const unclosed = stack[stack.length - 1];
    throw new DaisymaidParseError(
      unclosed?.openLine ?? lines.length,
      "Unclosed block missing end"
    );
  }

  const edges: EdgeDefinition[] = [];
  for (const [i, pending] of pendingEdges.entries()) {
    if (!declaredBoxes.has(pending.from)) {
      throw new DaisymaidParseError(
        pending.line,
        `Edge source box must be placed explicitly before use: ${pending.from}`
      );
    }
    if (!declaredBoxes.has(pending.to)) {
      throw new DaisymaidParseError(
        pending.line,
        `Edge target box must be placed explicitly before use: ${pending.to}`
      );
    }
    edges.push({
      id: `edge_${i}_${pending.from}_${pending.to}`,
      from: pending.from,
      to: pending.to,
      style: pending.style,
      startArrow: pending.startArrow,
      endArrow: pending.endArrow,
      ...(pending.label !== undefined ? { label: pending.label } : {})
    });
  }

  return { config, root, edges, legend };
}
