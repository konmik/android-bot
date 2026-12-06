const IDENTIFIER_PATTERN = /^[A-Za-z_][A-Za-z0-9_-]*$/;

export type NodeId = string & { readonly __brand: "NodeId" };
export type GroupId = string & { readonly __brand: "GroupId" };

export function isNodeId(value: string): value is NodeId {
  return IDENTIFIER_PATTERN.test(value);
}

export function isGroupId(value: string): value is GroupId {
  return IDENTIFIER_PATTERN.test(value);
}

export type ThemeName = "dark" | "light";
export type FlexDirection = "row" | "column";
export type FlexAlign = "start" | "center" | "end" | "stretch";
export type FlexJustify =
  | "start"
  | "center"
  | "end"
  | "space-between"
  | "space-around"
  | "space-evenly";
export type BoxShape = "rect" | "rounded";
export type PortSide = "top" | "bottom" | "left" | "right";
export type EdgeStyle = "solid" | "dashed" | "thick";
export type ArrowHead = "none" | "point";

export interface BoxItem {
  readonly kind: "box";
  readonly id: NodeId;
  readonly label: string;
  readonly shape: BoxShape;
  readonly grow: number;
  readonly minWidth?: number;
  readonly minHeight?: number;
}

export interface SpacerItem {
  readonly kind: "spacer";
  readonly grow: number;
  readonly width: number;
  readonly height: number;
}

export interface FlexContainerFields {
  readonly direction: FlexDirection;
  readonly align: FlexAlign;
  readonly justify: FlexJustify;
  readonly padding: number;
  readonly grow: number;
  readonly children: readonly LayoutItem[];
}

export interface ContainerItem extends FlexContainerFields {
  readonly kind: "container";
}

export interface GroupItem extends FlexContainerFields {
  readonly kind: "group";
  readonly id: GroupId;
  readonly title: string;
}

export type LayoutItem = BoxItem | SpacerItem | ContainerItem | GroupItem;

export interface EdgeAppearance {
  readonly style: EdgeStyle;
  readonly startArrow: ArrowHead;
  readonly endArrow: ArrowHead;
}

export interface EdgeDefinition extends EdgeAppearance {
  readonly id: string;
  readonly from: NodeId;
  readonly to: NodeId;
  readonly label?: string;
}

export interface LegendItem extends EdgeAppearance {
  readonly label: string;
  readonly edgeLabel?: string;
}

export interface DiagramConfig {
  readonly theme: ThemeName;
  readonly cornerRadius: number;
  readonly padding: number;
}

export interface DiagramDocument {
  readonly config: DiagramConfig;
  readonly root: ContainerItem;
  readonly edges: readonly EdgeDefinition[];
  readonly legend: readonly LegendItem[];
}

export interface Point {
  readonly x: number;
  readonly y: number;
}

export interface Rect {
  readonly x: number;
  readonly y: number;
  readonly width: number;
  readonly height: number;
}

export interface MeasuredText {
  readonly lines: readonly string[];
  readonly width: number;
  readonly height: number;
  readonly lineHeight: number;
}

export interface PlacedBox {
  readonly id: NodeId;
  readonly shape: BoxShape;
  readonly rect: Rect;
  readonly text: MeasuredText;
  readonly groupId?: GroupId;
}

export interface PlacedGroup {
  readonly id: GroupId;
  readonly title: string;
  readonly rect: Rect;
}

export interface LayoutResult {
  readonly boxes: ReadonlyMap<NodeId, PlacedBox>;
  readonly groups: readonly PlacedGroup[];
  readonly contentBounds: Rect;
}

export interface PlacedEdgeLabel {
  readonly text: MeasuredText;
  readonly rect: Rect;
}

export interface RoutedEdge {
  readonly def: EdgeDefinition;
  readonly points: readonly Point[];
  readonly label?: PlacedEdgeLabel;
}

export interface PlacedLegendItem {
  readonly item: LegendItem;
  readonly y: number;
}

export interface PlacedLegend {
  readonly rect: Rect;
  readonly sampleStartX: number;
  readonly sampleEndX: number;
  readonly labelX: number;
  readonly items: readonly PlacedLegendItem[];
}

export interface RoutedDiagram {
  readonly config: DiagramConfig;
  readonly layout: LayoutResult;
  readonly edges: readonly RoutedEdge[];
  readonly legend?: PlacedLegend;
  readonly viewBox: Rect;
}

export class DaisymaidParseError extends Error {
  readonly line: number;

  constructor(line: number, message: string) {
    super(`Line ${line}: ${message}`);
    this.name = "DaisymaidParseError";
    this.line = line;
  }
}
