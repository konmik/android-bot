import type { MeasuredText } from "./types.js";

const CHAR_WIDTH_FACTORS: Readonly<Record<string, number>> = {
  " ": 0.3,
  "!": 0.34,
  "\"": 0.42,
  "#": 0.62,
  "$": 0.56,
  "%": 0.78,
  "&": 0.68,
  "'": 0.25,
  "(": 0.36,
  ")": 0.36,
  "*": 0.44,
  "+": 0.56,
  ",": 0.3,
  "-": 0.38,
  ".": 0.3,
  "/": 0.4,
  ":": 0.32,
  ";": 0.32,
  "<": 0.56,
  "=": 0.56,
  ">": 0.56,
  "?": 0.48,
  "@": 0.84,
  "[": 0.36,
  "\\": 0.4,
  "]": 0.36,
  "^": 0.52,
  "_": 0.56,
  "`": 0.36,
  "{": 0.42,
  "|": 0.3,
  "}": 0.42,
  "~": 0.56,
  "f": 0.36,
  "i": 0.28,
  "j": 0.3,
  "l": 0.28,
  "m": 0.82,
  "r": 0.38,
  "t": 0.38,
  "w": 0.74,
  "I": 0.3,
  "J": 0.48,
  "L": 0.52,
  "M": 0.78,
  "W": 0.84
};

const WIDTH_SAFETY_MULTIPLIER = 1.08;

export const BOX_FONT_SIZE = 16;
export const GROUP_TITLE_FONT_SIZE = 16;
export const EDGE_LABEL_FONT_SIZE = 13;
export const LEGEND_FONT_SIZE = 13;
export const EDGE_LABEL_MAX_WIDTH = 170;
export const EDGE_LABEL_PAD_X = 7;
export const EDGE_LABEL_PAD_Y = 3;

export function measureEdgeLabelBox(label: string): {
  readonly text: MeasuredText;
  readonly width: number;
  readonly height: number;
} {
  const text = measureWrappedText(label, EDGE_LABEL_FONT_SIZE, EDGE_LABEL_MAX_WIDTH);
  return {
    text,
    width: text.width + EDGE_LABEL_PAD_X * 2,
    height: text.height + EDGE_LABEL_PAD_Y * 2
  };
}

export function measureLineWidth(text: string, fontSize: number): number {
  let units = 0;
  for (const ch of text) {
    const mapped = CHAR_WIDTH_FACTORS[ch];
    if (mapped !== undefined) {
      units += mapped;
    } else if (ch >= "A" && ch <= "Z") {
      units += 0.63;
    } else if (ch >= "0" && ch <= "9") {
      units += 0.56;
    } else {
      units += 0.53;
    }
  }
  return units * fontSize * WIDTH_SAFETY_MULTIPLIER;
}

export function measureWrappedText(
  rawText: string,
  fontSize: number,
  maxWidth: number
): MeasuredText {
  const lineHeight = Math.round(fontSize * 1.5);
  const paragraphs = rawText.replace(/\\n/g, "\n").split("\n");
  const lines: string[] = [];

  for (const paragraph of paragraphs) {
    const trimmed = paragraph.trim();
    if (trimmed.length === 0) {
      lines.push("");
      continue;
    }
    const words = trimmed.split(/\s+/);
    let current = "";
    for (const word of words) {
      if (current.length === 0) {
        current = word;
        continue;
      }
      const candidate = `${current} ${word}`;
      if (measureLineWidth(candidate, fontSize) <= maxWidth) {
        current = candidate;
      } else {
        lines.push(current);
        current = word;
      }
    }
    if (current.length > 0) {
      lines.push(current);
    }
  }

  const width = lines.reduce(
    (max, line) => Math.max(max, measureLineWidth(line, fontSize)),
    0
  );

  return {
    lines,
    width: Math.ceil(width),
    height: lines.length * lineHeight,
    lineHeight
  };
}
