import i18n from "~/i18n";
import type { ReplyMark, ToolPart } from "~/types";

export function sourceLabel(mark: ReplyMark) {
  if (mark.draft) return i18n.t("message:source.draft");
  const name = mark.label || i18n.t("message:source.unknown");
  if (!mark.after) return name;
  const action = mark.after === "AWAITING_APPROVAL" ? "handover" :
    mark.after === "STEP_LIMIT" ? "paused" : "resumed";
  return `${i18n.t(`message:source.${action}`)} · ${name}`;
}

export function toolState(tool: ToolPart) {
  const state = tool.metadata?.state;
  return typeof state === "string" ? state : undefined;
}

export function toolLabel(tool: ToolPart) {
  const state = toolState(tool);
  return state ? i18n.t(`message:source.${state}`, { defaultValue: "" }) : "";
}
