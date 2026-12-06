import type { EdgeAppearance, Point, Rect } from "./types.js";

interface Connection extends EdgeAppearance {
  readonly points: readonly Point[];
}

export interface ConnectionDrawing {
  readonly viewport: Rect;
  readonly cornerRadius: number;
  readonly color: string;
  readonly edges: readonly Connection[];
}

export function drawConnections(canvas: HTMLCanvasElement, drawing: ConnectionDrawing): void {
  const canvasContext = canvas.getContext("2d");
  if (canvasContext === null) {
    throw new Error("Daisymaid requires a 2D canvas context");
  }
  const context = canvasContext;

  function insetEndpoint(endpoint: Point, neighbor: Point): Point {
    const dx = neighbor.x - endpoint.x;
    const dy = neighbor.y - endpoint.y;
    const length = Math.hypot(dx, dy);
    if (length <= 1) {
      return endpoint;
    }
    const pull = Math.min(1, length * 0.4);
    return { x: endpoint.x + dx / length * pull, y: endpoint.y + dy / length * pull };
  }

  function drawRoundedLine(points: readonly Point[]): void {
    const first = points[0];
    if (!first) {
      return;
    }
    context.beginPath();
    context.moveTo(first.x, first.y);
    for (let i = 1; i < points.length; i++) {
      const current = points[i];
      const previous = points[i - 1];
      const next = points[i + 1];
      if (!current || !previous) {
        continue;
      }
      if (!next) {
        context.lineTo(current.x, current.y);
        continue;
      }
      const dx1 = current.x - previous.x;
      const dy1 = current.y - previous.y;
      const dx2 = next.x - current.x;
      const dy2 = next.y - current.y;
      const length1 = Math.hypot(dx1, dy1);
      const length2 = Math.hypot(dx2, dy2);
      if (length1 < 1e-5 || length2 < 1e-5 || drawing.cornerRadius <= 0) {
        context.lineTo(current.x, current.y);
        continue;
      }
      const nx1 = dx1 / length1;
      const ny1 = dy1 / length1;
      const nx2 = dx2 / length2;
      const ny2 = dy2 / length2;
      const angle = Math.acos(Math.max(-1, Math.min(1, nx1 * nx2 + ny1 * ny2)));
      if (angle < 1e-5 || Math.abs(Math.PI - angle) < 1e-5) {
        context.lineTo(current.x, current.y);
        continue;
      }
      const cut = Math.min(drawing.cornerRadius / Math.sin(angle / 2), length1 / 2, length2 / 2);
      context.lineTo(current.x - nx1 * cut, current.y - ny1 * cut);
      context.quadraticCurveTo(current.x, current.y, current.x + nx2 * cut, current.y + ny2 * cut);
    }
    context.stroke();
  }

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
      const points = [...edge.points];
      const first = points[0];
      const second = points[1];
      const lastIndex = points.length - 1;
      const last = points[lastIndex];
      const beforeLast = points[lastIndex - 1];
      if (!first || !second || !last || !beforeLast) {
        continue;
      }
      const start = edge.startArrow === "point" ? insetEndpoint(first, second) : first;
      const end = edge.endArrow === "point" ? insetEndpoint(last, beforeLast) : last;
      points[0] = start;
      points[lastIndex] = end;
      context.lineWidth = edge.style === "thick" ? 2.5 : 1.25;
      context.setLineDash(edge.style === "dashed" ? [5, 4] : []);
      drawRoundedLine(points);
      if (edge.startArrow === "point") {
        drawArrow(start, second);
      }
      if (edge.endArrow === "point") {
        drawArrow(end, beforeLast);
      }
    }
  }

  draw();
  window.addEventListener("resize", draw);
}
