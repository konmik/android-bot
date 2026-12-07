import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { mkdtempSync, readFileSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import test from "node:test";
import { Script } from "node:vm";
import {
  DaisymaidParseError,
  extractDaisymaidBlock,
  layoutDiagram,
  parseDaisymaid,
  renderDaisymaid,
  renderHtml,
  routeDiagram,
  type Rect
} from "../index.js";
import type { ConnectionDrawing } from "../browser.js";

function readDrawing(html: string): ConnectionDrawing {
  const match = /document\.querySelector\("\.edges"\),(.+)\);<\/script>/.exec(html);
  assert.ok(match?.[1]);
  return JSON.parse(match[1]) as ConnectionDrawing;
}

function rectsOverlap(a: Rect, b: Rect): boolean {
  return (
    a.x < b.x + b.width &&
    a.x + a.width > b.x &&
    a.y < b.y + b.height &&
    a.y + a.height > b.y
  );
}

test("flex row and column place boxes explicitly with automatic spacing, alignment, and spacer", () => {
  const input = [
    "daisymaid column align=stretch",
    "  row align=center",
    "    A[\"Alpha\"]",
    "    spacer width=30 height=10",
    "    B[\"Beta\"]",
    "  end",
    "  C[\"Gamma\"]",
    "  A --> B",
    "  B --> C"
  ].join("\n");

  const doc = parseDaisymaid(input);
  const layout = layoutDiagram(doc);
  const firstEdge = doc.edges[0];
  const secondEdge = doc.edges[1];
  assert.ok(firstEdge && secondEdge);
  const a = layout.boxes.get(firstEdge.from);
  const b = layout.boxes.get(firstEdge.to);
  const c = layout.boxes.get(secondEdge.to);

  assert.ok(a && b && c);
  assert.equal(a.rect.y, b.rect.y);
  assert.ok(b.rect.x > a.rect.x + a.rect.width + 30);
  assert.ok(c.rect.y > a.rect.y + a.rect.height);
  assert.equal(c.rect.width, b.rect.x + b.rect.width - a.rect.x);
});

test("automatic spacing widens gaps for labeled arrows and rejects manual gap option", () => {
  assert.throws(
    () => parseDaisymaid("daisymaid column gap=40\n  A[\"One\"]\n  B[\"Two\"]\n  A --> B"),
    DaisymaidParseError
  );

  const plainDoc = parseDaisymaid(
    "daisymaid column\n  A[\"Top\"]\n  B[\"Bottom\"]\n  A --> B"
  );
  const labeledDoc = parseDaisymaid(
    "daisymaid column\n  A[\"Top\"]\n  B[\"Bottom\"]\n  A -->|\"State update\"| B"
  );
  const plainLayout = layoutDiagram(plainDoc);
  const labeledLayout = layoutDiagram(labeledDoc);

  const plainEdge = plainDoc.edges[0];
  const labeledEdge = labeledDoc.edges[0];
  assert.ok(plainEdge && labeledEdge);
  const plainFrom = plainLayout.boxes.get(plainEdge.from);
  const plainTo = plainLayout.boxes.get(plainEdge.to);
  const labeledFrom = labeledLayout.boxes.get(labeledEdge.from);
  const labeledTo = labeledLayout.boxes.get(labeledEdge.to);
  assert.ok(plainFrom && plainTo && labeledFrom && labeledTo);

  const plainGap = plainTo.rect.y - (plainFrom.rect.y + plainFrom.rect.height);
  const labeledGap =
    labeledTo.rect.y - (labeledFrom.rect.y + labeledFrom.rect.height);

  assert.ok(labeledGap > plainGap);

  const horizDoc = parseDaisymaid(
    "daisymaid row\n  A[\"Left\"]\n  B[\"Right\"]\n  A -->|\"Long horizontal label\"| B"
  );
  const horizLayout = layoutDiagram(horizDoc);
  const horizRouted = routeDiagram(horizDoc, horizLayout);
  const horizEdge = horizDoc.edges[0];
  assert.ok(horizEdge);
  const leftBox = horizLayout.boxes.get(horizEdge.from);
  const rightBox = horizLayout.boxes.get(horizEdge.to);
  const labelRect = horizRouted.edges[0]?.label?.rect;
  assert.ok(leftBox && rightBox && labelRect);
  assert.equal(rectsOverlap(labelRect, leftBox.rect), false);
  assert.equal(rectsOverlap(labelRect, rightBox.rect), false);
});

test("rejects edges referencing boxes not explicitly placed in layout", () => {
  const input = [
    "daisymaid column",
    "  A[\"Only A\"]",
    "  A --> MissingBox"
  ].join("\n");

  assert.throws(
    () => parseDaisymaid(input),
    (err: unknown) =>
      err instanceof DaisymaidParseError &&
      err.line === 3 &&
      err.message.includes("MissingBox")
  );
});

test("rejects duplicate box ids and unclosed blocks", () => {
  assert.throws(
    () => parseDaisymaid("daisymaid column\n  A[\"One\"]\n  A[\"Two\"]"),
    DaisymaidParseError
  );
  assert.throws(
    () => parseDaisymaid("daisymaid column\n  row\n    A[\"One\"]"),
    DaisymaidParseError
  );
  assert.throws(
    () => parseDaisymaid("daisymaid column\n  A[\"One\"]\nend"),
    DaisymaidParseError
  );
});

test("extracts daisymaid fenced block from markdown", () => {
  const md = [
    "# Doc",
    "```daisymaid",
    "daisymaid row",
    "  A[\"Start\"]",
    "  B[\"End\"]",
    "  A --> B",
    "```"
  ].join("\n");

  const block = extractDaisymaidBlock(md);
  assert.ok(block !== null);
  assert.ok(block.includes("A --> B"));
});

test("renders a standalone HTML document with native text and a canvas for connections", () => {
  const input = "daisymaid row\n  A[\"First\\nSecond\"]\n  B[\"End\"]\n  A --> B";
  const html = renderDaisymaid(input);
  assert.ok(html.startsWith("<!DOCTYPE html>\n<html lang=\"en\">"));
  assert.ok(html.endsWith("</html>"));
  assert.match(html, /<meta charset="utf-8">/);
  assert.match(html, /<style>[\s\S]+<\/style>/);
  assert.match(html, /<div class="node" id="node-A"/);
  assert.match(html, /First<br>Second/);
  assert.match(html, /<canvas class="edges" aria-hidden="true"/);
  assert.match(html, /background-color: #1f2020/);
  assert.doesNotMatch(html, /<svg\b|<path\b|<script\s+src=|<link\b/);
  assert.doesNotMatch(html, /class="legend"/);
  const script = /<script>([\s\S]+)<\/script>/.exec(html);
  assert.ok(script?.[1]);
  assert.doesNotThrow(() => new Script(script[1]!));
});

test("positions HTML elements relative to the routed viewport", () => {
  const doc = parseDaisymaid("daisymaid row\n  A[\"One\"]\n  B[\"Two\"]\n  A --> B");
  const routed = routeDiagram(doc, layoutDiagram(doc));
  const viewport = { ...routed.viewBox, x: -100, y: -50 };
  const html = renderHtml({ ...routed, viewBox: viewport });
  for (const box of routed.layout.boxes.values()) {
    assert.ok(html.includes(`id="node-${box.id}" style="left:${box.rect.x + 100}px;top:${box.rect.y + 50}px;width:${box.rect.width}px;height:${box.rect.height}px`));
  }
  const drawing = readDrawing(html);
  assert.deepEqual(drawing.viewport, viewport);
  assert.deepEqual(drawing.edges[0]?.points, routed.edges[0]?.points);
});

test("escapes text in nodes, groups, edge labels, and legends", () => {
  const payload = "</script><img src=x onerror=alert(1)>";
  const html = renderDaisymaid([
    "daisymaid row",
    `  subgraph G["${payload}"]`,
    `    A["${payload}"]`,
    "  end",
    "  B[\"A & B's <value>\"]",
    `  A -->|"${payload}"| B`,
    "  legend",
    `    -->|"${payload}"| "${payload}"`,
    "  end"
  ].join("\n"));
  assert.doesNotMatch(html, /<img\b/);
  assert.equal(html.match(/<script>/g)?.length, 1);
  assert.equal(html.match(/<\/script>/g)?.length, 1);
  assert.match(html, /&lt;\/script&gt;/);
  assert.match(html, /A &amp; B&#39;s/);
  assert.match(html, /&lt;value&gt;/);
  assert.doesNotThrow(() => readDrawing(html));
});

test("renders edge styles, arrowheads, light theme, and optional legend", () => {
  const input = [
    "---",
    "theme: light",
    "---",
    "daisymaid row",
    "  A(\"Input\")",
    "  B[\"Output\"]",
    "  A -.->|\"async\"| B",
    "  B <==> A",
    "  legend",
    "    --> \"Control\"",
    "    -.->|\"state\"| \"Async state\"",
    "  end"
  ].join("\n");

  const html = renderDaisymaid(input);
  assert.ok(html.includes("background-color: #ffffff"));
  assert.ok(html.includes("class=\"legend\""));
  assert.ok(html.includes("Async state"));
  assert.ok(html.includes("border-radius:10px"));
  const drawing = readDrawing(html);
  assert.equal(drawing.color, "#444444");
  assert.equal(drawing.cornerRadius, 12);
  assert.deepEqual(drawing.edges.map(({ style, startArrow, endArrow }) => ({ style, startArrow, endArrow })), [
    { style: "dashed", startArrow: "none", endArrow: "point" },
    { style: "thick", startArrow: "point", endArrow: "point" },
    { style: "solid", startArrow: "none", endArrow: "point" },
    { style: "dashed", startArrow: "none", endArrow: "point" }
  ]);
});

test("parallel labeled edges route without label or box overlap", () => {
  const input = [
    "daisymaid column",
    "  Top[\"CommandClient\"]",
    "  Bot[\"ServiceConnection\"]",
    "  Top --> Bot",
    "  Bot -->|\"PiConnectionStatus\"| Top",
    "  Bot -->|\"JSON session updates\"| Top"
  ].join("\n");

  const doc = parseDaisymaid(input);
  const layout = layoutDiagram(doc);
  const routed = routeDiagram(doc, layout);
  const labelRects = routed.edges
    .map((e) => e.label?.rect)
    .filter((r): r is Rect => r !== undefined);

  assert.equal(labelRects.length, 2);
  const firstLabel = labelRects[0];
  const secondLabel = labelRects[1];
  assert.ok(firstLabel && secondLabel);
  assert.equal(rectsOverlap(firstLabel, secondLabel), false);
  for (const labelRect of labelRects) {
    for (const box of layout.boxes.values()) {
      assert.equal(rectsOverlap(labelRect, box.rect), false);
    }
  }
});

test("reference architecture diagram has zero label overlaps and CLI renders HTML", () => {
  const mapMdPath = resolve(process.cwd(), "../diagrams/rewrite-map.md");
  const rawMd = readFileSync(mapMdPath, "utf8");
  const block = extractDaisymaidBlock(rawMd);
  assert.ok(block !== null);

  const doc = parseDaisymaid(block);
  const layout = layoutDiagram(doc);
  const routed = routeDiagram(doc, layout);

  assert.equal(layout.boxes.size, 27);
  assert.equal(layout.groups.length, 13);
  assert.equal(routed.edges.length, 54);

  const labelRects = routed.edges
    .map((e) => e.label?.rect)
    .filter((r): r is Rect => r !== undefined);
  assert.equal(labelRects.length, 14);

  for (let i = 0; i < labelRects.length; i++) {
    const a = labelRects[i];
    if (!a) {
      continue;
    }
    for (let j = i + 1; j < labelRects.length; j++) {
      const b = labelRects[j];
      if (!b) {
        continue;
      }
      assert.equal(rectsOverlap(a, b), false);
    }
    for (const box of layout.boxes.values()) {
      assert.equal(rectsOverlap(a, box.rect), false);
    }
  }

  const tempDir = mkdtempSync(join(tmpdir(), "daisymaid-test-"));
  try {
    const outHtml = join(tempDir, "out.html");
    const cliPath = resolve(process.cwd(), "dist/cli.js");
    execFileSync(process.execPath, [cliPath, mapMdPath, "-o", outHtml], {
      encoding: "utf8"
    });
    const html = readFileSync(outHtml, "utf8");
    assert.ok(html.startsWith("<!DOCTYPE html>"));
    assert.ok(html.endsWith("</html>"));
    assert.ok(html.includes("MainActivity"));
    assert.ok(html.includes("PiProcessNotificationTracker"));
    assert.ok(html.includes("Conversation"));
    assert.ok(html.includes("storage /root"));
    const drawing = readDrawing(html);
    assert.equal(drawing.edges.length, doc.edges.length + doc.legend.length);
    assert.equal(html.match(/class="node"/g)?.length, layout.boxes.size);
    assert.equal(html.match(/class="cluster-frame"/g)?.length, layout.groups.length);
    assert.equal(html.match(/class="edge-label"/g)?.length, labelRects.length);

    const stdinHtml = execFileSync(process.execPath, [cliPath], {
      input: "daisymaid row\n  A[\"One\"]\n  B[\"Two\"]\n  A --> B\n",
      encoding: "utf8"
    });
    assert.ok(stdinHtml.startsWith("<!DOCTYPE html>"));
    assert.ok(stdinHtml.includes("One"));
    assert.ok(stdinHtml.includes("Two"));
    const help = execFileSync(process.execPath, [cliPath, "--help"], { encoding: "utf8" });
    assert.match(help, /output\.html/);
  } finally {
    rmSync(tempDir, { recursive: true, force: true });
  }
});
