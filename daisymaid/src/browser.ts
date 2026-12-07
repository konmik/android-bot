import type { Point, Rect } from "./types.js";
import type { ConnectionPath } from "./connections.js";

export interface ConnectionDrawing {
  readonly viewport: Rect;
  readonly cornerRadius: number;
  readonly color: string;
  readonly edges: readonly ConnectionPath[];
}

export function drawConnections(canvas: HTMLCanvasElement, drawing: ConnectionDrawing): void {
  const canvasContext = canvas.getContext("2d");
  if (canvasContext === null) {
    throw new Error("Daisymaid requires a 2D canvas context");
  }
  const context = canvasContext;

  function drawArrow(endpoint: Point, neighbor: Point): void {
    const angle = Math.atan2(endpoint.y - neighbor.y, endpoint.x - neighbor.x);
    context.save();
    context.translate(endpoint.x, endpoint.y);
    context.rotate(angle);
    context.beginPath();
    context.moveTo(0, 0);
    context.lineTo(-9, -3.6);
    context.lineTo(-9, 3.6);
    context.closePath();
    context.fill();
    context.restore();
  }

  function draw(): void {
    const ratio = window.devicePixelRatio;
    canvas.width = Math.ceil(drawing.viewport.width * ratio);
    canvas.height = Math.ceil(drawing.viewport.height * ratio);
    context.setTransform(ratio, 0, 0, ratio, -drawing.viewport.x * ratio, -drawing.viewport.y * ratio);
    context.strokeStyle = drawing.color;
    context.fillStyle = drawing.color;
    context.lineCap = "round";
    context.lineJoin = "round";

    for (const edge of drawing.edges) {
      const first = edge.path[0]?.point;
      const second = edge.points[1];
      const last = edge.path[edge.path.length - 1]?.point;
      const beforeLast = edge.points[edge.points.length - 2];
      if (!first || !second || !last || !beforeLast) {
        continue;
      }
      context.save();
      for (const gap of edge.gaps) {
        context.beginPath();
        context.rect(drawing.viewport.x, drawing.viewport.y, drawing.viewport.width, drawing.viewport.height);
        context.moveTo(gap.x + gap.radius, gap.y);
        context.arc(gap.x, gap.y, gap.radius, 0, Math.PI * 2);
        context.clip("evenodd");
      }
      context.lineWidth = edge.style === "thick" ? 2.5 : 1.25;
      context.setLineDash(edge.style === "dashed" ? [5, 4] : []);
      context.beginPath();
      for (const command of edge.path) {
        if (command.kind === "move") {
          context.moveTo(command.point.x, command.point.y);
        } else if (command.kind === "line") {
          context.lineTo(command.point.x, command.point.y);
        } else {
          context.bezierCurveTo(command.control1.x, command.control1.y, command.control2.x, command.control2.y, command.point.x, command.point.y);
        }
      }
      context.stroke();
      if (edge.startArrow === "point") {
        drawArrow(first, second);
      }
      if (edge.endArrow === "point") {
        drawArrow(last, beforeLast);
      }
      context.restore();
    }
  }

  draw();
  window.addEventListener("resize", draw);
}
