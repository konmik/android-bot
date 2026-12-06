import { layoutDiagram } from "./layout.js";
import { extractDaisymaidBlock, parseDaisymaid } from "./parser.js";
import { renderHtml } from "./render.js";
import { routeDiagram } from "./router.js";

export * from "./types.js";
export { extractDaisymaidBlock, parseDaisymaid } from "./parser.js";
export { layoutDiagram } from "./layout.js";
export { routeDiagram } from "./router.js";
export { renderHtml } from "./render.js";

export function renderDaisymaid(source: string): string {
  const doc = parseDaisymaid(extractDaisymaidBlock(source) ?? source);
  const layout = layoutDiagram(doc);
  return renderHtml(routeDiagram(doc, layout));
}
