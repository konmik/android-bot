import { drawConnections, type ConnectionDrawing } from "./browser.js";
import { createConnectionPaths } from "./connections.js";
import {
  BOX_FONT_SIZE,
  EDGE_LABEL_FONT_SIZE,
  GROUP_TITLE_FONT_SIZE,
  LEGEND_FONT_SIZE,
  measureLineWidth
} from "./measure.js";
import type {
  MeasuredText,
  PlacedBox,
  PlacedEdgeLabel,
  PlacedGroup,
  PlacedLegend,
  Rect,
  RoutedDiagram,
  ThemeName
} from "./types.js";

interface ThemePalette {
  readonly background: string;
  readonly groupFill: string;
  readonly groupStroke: string;
  readonly groupTitle: string;
  readonly boxFill: string;
  readonly boxStroke: string;
  readonly boxText: string;
  readonly edgeStroke: string;
  readonly edgeLabelBg: string;
  readonly edgeLabelText: string;
  readonly legendFill: string;
  readonly legendStroke: string;
}

const PALETTES: Readonly<Record<ThemeName, ThemePalette>> = {
  dark: {
    background: "#1f2020",
    groupFill: "#474949",
    groupStroke: "rgba(255, 255, 255, 0.25)",
    groupTitle: "#f9fffe",
    boxFill: "#1f2020",
    boxStroke: "#cccccc",
    boxText: "#cccccc",
    edgeStroke: "#d3d3d3",
    edgeLabelBg: "rgba(88, 88, 88, 0.92)",
    edgeLabelText: "#e6e6e6",
    legendFill: "#2a2b2b",
    legendStroke: "rgba(255, 255, 255, 0.25)"
  },
  light: {
    background: "#ffffff",
    groupFill: "#f5f5f5",
    groupStroke: "#c7c7c7",
    groupTitle: "#222222",
    boxFill: "#ffffff",
    boxStroke: "#333333",
    boxText: "#222222",
    edgeStroke: "#444444",
    edgeLabelBg: "rgba(240, 240, 240, 0.94)",
    edgeLabelText: "#222222",
    legendFill: "#f9f9f9",
    legendStroke: "#cccccc"
  }
};

function escapeHtml(text: string): string {
  return text
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;")
    .replace(/'/g, "&#39;");
}

function formatCoord(value: number): string {
  const rounded = Math.round(value * 100) / 100;
  return rounded === 0 ? "0" : String(rounded);
}

function rectStyle(rect: Rect, viewport: Rect): string {
  return `left:${formatCoord(rect.x - viewport.x)}px;top:${formatCoord(rect.y - viewport.y)}px;width:${formatCoord(rect.width)}px;height:${formatCoord(rect.height)}px`;
}

function renderText(text: MeasuredText, className: string): string {
  const lines = text.lines.map(escapeHtml).join("<br>");
  return `<span class="${className}" style="line-height:${text.lineHeight}px">${lines}</span>`;
}

function renderGroupFrame(group: PlacedGroup, viewport: Rect): string {
  return `<div class="cluster-frame" id="group-${escapeHtml(group.id)}" style="${rectStyle(group.rect, viewport)}" aria-hidden="true"></div>`;
}

function renderGroupTitle(group: PlacedGroup, viewport: Rect): string {
  const width = Math.ceil(measureLineWidth(group.title, GROUP_TITLE_FONT_SIZE)) + 14;
  const rect = {
    x: group.rect.x + (group.rect.width - width) / 2,
    y: group.rect.y + 7,
    width,
    height: 22
  };
  return `<div class="cluster-title" data-group="${escapeHtml(group.id)}" style="${rectStyle(rect, viewport)}">${escapeHtml(group.title)}</div>`;
}

function renderBox(box: PlacedBox, viewport: Rect): string {
  const radius = box.shape === "rounded" ? 10 : 2;
  return `<div class="node" id="node-${escapeHtml(box.id)}" style="${rectStyle(box.rect, viewport)};border-radius:${radius}px">${renderText(box.text, "node-label")}</div>`;
}

function renderEdgeLabel(edgeId: string, label: PlacedEdgeLabel, viewport: Rect): string {
  return `<div class="edge-label" data-edge="${escapeHtml(edgeId)}" style="${rectStyle(label.rect, viewport)}">${renderText(label.text, "edge-label-text")}</div>`;
}

function renderLegend(legend: PlacedLegend, viewport: Rect): string {
  const rows = legend.items.map(({ item, y }) => {
    const labelRect = {
      x: legend.labelX,
      y: y - 14,
      width: legend.rect.x + legend.rect.width - legend.labelX,
      height: 28
    };
    const label = `<span class="legend-label" style="${rectStyle(labelRect, legend.rect)}">${escapeHtml(item.label)}</span>`;
    const pillRect = {
      x: (legend.sampleStartX + legend.sampleEndX) / 2 - 18,
      y: y - 8,
      width: 36,
      height: 16
    };
    const pill = item.edgeLabel !== undefined
      ? `<span class="legend-edge-label" style="${rectStyle(pillRect, legend.rect)}">${escapeHtml(item.edgeLabel)}</span>`
      : "";
    return `${pill}${label}`;
  }).join("");
  return `<section class="legend" aria-label="Legend" style="${rectStyle(legend.rect, viewport)}">${rows}</section>`;
}

function renderStyles(palette: ThemePalette, theme: ThemeName): string {
  return `<style>
* { box-sizing: border-box; }
html { color-scheme: ${theme}; background-color: ${palette.background}; }
body { margin: 0; color: ${palette.boxText}; font-family: 'trebuchet ms', verdana, arial, sans-serif; }
.daisymaid { position: relative; isolation: isolate; }
.daisymaid div, .daisymaid section, .daisymaid canvas, .legend span { position: absolute; }
.cluster-frame { background: ${palette.groupFill}; border: 1px solid ${palette.groupStroke}; border-radius: 4px; }
.edges { inset: 0; pointer-events: none; }
.cluster-title, .node, .edge-label { display: flex; align-items: center; justify-content: center; text-align: center; white-space: pre; }
.cluster-title { font-size: ${GROUP_TITLE_FONT_SIZE}px; line-height: 22px; background: ${palette.groupFill}; color: ${palette.groupTitle}; border-radius: 3px; }
.node { background: ${palette.boxFill}; border: 1px solid ${palette.boxStroke}; color: ${palette.boxText}; font-size: ${BOX_FONT_SIZE}px; }
.edge-label, .legend-edge-label { background: ${palette.edgeLabelBg}; color: ${palette.edgeLabelText}; border-radius: 3px; }
.edge-label { font-size: ${EDGE_LABEL_FONT_SIZE}px; }
.legend-frame { background: ${palette.legendFill}; border: 1px solid ${palette.legendStroke}; border-radius: 4px; }
.legend { margin: 0; }
.legend-label { font-size: ${LEGEND_FONT_SIZE}px; line-height: 28px; white-space: pre; }
.legend-edge-label { font-size: 10px; line-height: 16px; text-align: center; white-space: pre; }
.connections { position: absolute; width: 1px; height: 1px; margin: -1px; padding: 0; overflow: hidden; clip-path: inset(50%); white-space: nowrap; }
</style>`;
}

export function renderHtml(diagram: RoutedDiagram): string {
  const palette = PALETTES[diagram.config.theme];
  const viewport = diagram.viewBox;
  const placedLegend = diagram.legend;
  const legendEdges = placedLegend ? placedLegend.items.map(({ item, y }) => ({
    points: [
      { x: placedLegend.sampleStartX, y },
      { x: placedLegend.sampleEndX, y }
    ],
    style: item.style,
    startArrow: item.startArrow,
    endArrow: item.endArrow
  })) : [];
  const drawing: ConnectionDrawing = {
    viewport,
    cornerRadius: diagram.config.cornerRadius,
    color: palette.edgeStroke,
    edges: createConnectionPaths([
      ...diagram.edges.map((edge) => ({
        points: edge.points,
        style: edge.def.style,
        startArrow: edge.def.startArrow,
        endArrow: edge.def.endArrow
      })),
      ...legendEdges
    ], diagram.config.cornerRadius)
  };
  const frames = diagram.layout.groups.map((group) => renderGroupFrame(group, viewport)).join("");
  const titles = diagram.layout.groups.map((group) => renderGroupTitle(group, viewport)).join("");
  const boxes = [...diagram.layout.boxes.values()].map((box) => renderBox(box, viewport)).join("");
  const labels = diagram.edges.flatMap((edge) => edge.label
    ? [renderEdgeLabel(edge.def.id, edge.label, viewport)]
    : []).join("");
  const connections = diagram.edges.map((edge) => {
    const direction = edge.def.startArrow === "point"
      ? edge.def.endArrow === "point" ? "both directions" : "from"
      : edge.def.endArrow === "point" ? "to" : "connected to";
    const label = edge.def.label === undefined ? "" : `: ${edge.def.label}`;
    return `<li>${escapeHtml(`${edge.def.from} ${direction} ${edge.def.to}${label}`)}</li>`;
  }).join("");
  const legendFrame = diagram.legend
    ? `<div class="legend-frame" style="${rectStyle(diagram.legend.rect, viewport)}" aria-hidden="true"></div>`
    : "";
  const legend = diagram.legend ? renderLegend(diagram.legend, viewport) : "";
  const drawingJson = JSON.stringify(drawing).replace(/</g, "\\u003c");

  return [
    "<!DOCTYPE html>",
    "<html lang=\"en\">",
    "<head>",
    "<meta charset=\"utf-8\">",
    "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">",
    "<title>Daisymaid diagram</title>",
    renderStyles(palette, diagram.config.theme),
    "</head>",
    "<body>",
    `<main class="daisymaid" aria-label="Diagram" style="width:${formatCoord(viewport.width)}px;height:${formatCoord(viewport.height)}px">`,
    frames,
    legendFrame,
    `<canvas class="edges" aria-hidden="true" style="width:${formatCoord(viewport.width)}px;height:${formatCoord(viewport.height)}px"></canvas>`,
    titles,
    boxes,
    labels,
    legend,
    `<ul class="connections" aria-label="Connections">${connections}</ul>`,
    "</main>",
    `<script>(${drawConnections.toString()})(document.querySelector(".edges"),${drawingJson});</script>`,
    "</body>",
    "</html>"
  ].join("\n");
}
