import * as React from "react";
import { useTranslation } from "react-i18next";

import { sourceLabel, toolState } from "~/lib/reply-source";
import type { ReasoningPart, ReplyMark, ToolPart, UIMessagePart } from "~/types";

import { ChainOfThought } from "./chain-of-thought";
import { AudioPart } from "./parts/audio-part";
import { DocumentPart } from "./parts/document-part";
import { ImagePart } from "./parts/image-part";
import { ReasoningPart as ReasoningFallbackPart } from "./parts/reasoning-part";
import { ReasoningStepPart } from "./parts/reasoning-step-part";
import { TextPart } from "./parts/text-part";
import { ToolContextButton } from "./context-controls";
import { ToolPart as ToolStepPart } from "./parts/tool-part";
import { VideoPart } from "./parts/video-part";

type ThinkingStep =
  | {
      type: "reasoning";
      reasoning: ReasoningPart;
    }
  | {
      type: "tool";
      tool: ToolPart;
      index: number;
    };

type MessagePartBlock =
  | { type: "source"; mark: ReplyMark }
  | {
      type: "thinking";
      steps: ThinkingStep[];
    }
  | {
      type: "content";
      part: UIMessagePart;
      index: number;
    };

export function groupMessageParts(parts: UIMessagePart[], marks?: ReplyMark[]): MessagePartBlock[] {
  const result: MessagePartBlock[] = [];
  let currentThinkingSteps: ThinkingStep[] = [];

  const flushThinkingSteps = () => {
    if (currentThinkingSteps.length === 0) return;
    result.push({ type: "thinking", steps: currentThinkingSteps });
    currentThinkingSteps = [];
  };

  const starts = new Map(marks?.map((mark) => [mark.start, mark]));
  parts.forEach((part, index) => {
    const mark = starts.get(index);
    if (mark) {
      flushThinkingSteps();
      result.push({ type: "source", mark });
    }
    if (part.type === "reasoning") {
      currentThinkingSteps.push({ type: "reasoning", reasoning: part });
      return;
    }

    if (part.type === "tool") {
      currentThinkingSteps.push({ type: "tool", tool: part, index });
      return;
    }

    flushThinkingSteps();
    result.push({ type: "content", part, index });
  });

  flushThinkingSteps();
  return result;
}

interface MessagePartsProps {
  parts: UIMessagePart[];
  marks?: ReplyMark[];
  loading?: boolean;
  onToolApproval?: (toolCallId: string, approved: boolean, reason: string, answer?: string) => void | Promise<void>;
  onClickCitation?: (id: string) => void;
}

function renderContentPart(
  part: UIMessagePart,
  t: (key: string, options?: Record<string, unknown>) => string,
  loading?: boolean,
  onClickCitation?: (id: string) => void,
) {
  switch (part.type) {
    case "text":
      return <TextPart text={part.text} isAnimating={loading} onClickCitation={onClickCitation} />;
    case "image":
      return <ImagePart url={part.url} />;
    case "video":
      return <VideoPart url={part.url} />;
    case "audio":
      return <AudioPart url={part.url} />;
    case "document":
      return <DocumentPart url={part.url} fileName={part.fileName} mime={part.mime} />;
    case "reasoning":
      return (
        <ReasoningFallbackPart reasoning={part.reasoning} isFinished={part.finishedAt != null} />
      );
    case "server_tool":
      return <span className="text-xs text-muted-foreground">{part.toolName} · {t(`source.${part.status}`)}</span>;
    case "tool":
      return (
        <div className="text-xs text-muted-foreground">{t("message_parts.tool_step_hint")}</div>
      );
  }
}

export const MessageParts = React.memo(({
  parts,
  marks,
  loading = false,
  onToolApproval,
  onClickCitation,
}: MessagePartsProps) => {
  const { t } = useTranslation("message");
  const groupedParts = React.useMemo(() => groupMessageParts(parts, marks), [parts, marks]);

  return (
    <>
      {groupedParts.map((block, blockIndex) => {
        if (block.type === "source") {
          return <div key={`source-${block.mark.start}`} className="pt-1 text-xs font-medium text-muted-foreground">{sourceLabel(block.mark)}</div>;
        }
        if (block.type === "thinking") {
          const firstPending = block.steps.findIndex((step) => step.type === "tool" &&
            (toolState(step.tool) === "PENDING" || toolState(step.tool) === "UNKNOWN"));
          if (block.steps.length === 0) return null;

          const isReasoningOnlyBlock = block.steps.every((step) => step.type === "reasoning");
          const hasLoadingReasoning = block.steps.some(
            (step) => step.type === "reasoning" && step.reasoning.finishedAt == null,
          );
          const enableAdaptiveWidth = isReasoningOnlyBlock && !hasLoadingReasoning;

          return (
            <ChainOfThought
              key={`thinking-${blockIndex}`}
              className="my-1"
              collapsedVisibleCount={firstPending < 0 ? 2 : Math.max(2, block.steps.length - firstPending)}
              collapsedAdaptiveWidth={enableAdaptiveWidth}
              collapseLabel={t("message_parts.collapse_thinking")}
              showMoreLabel={(hiddenCount) =>
                t("message_parts.expand_thinking_steps", { count: hiddenCount })
              }
              steps={block.steps}
              renderStep={(step, stepIndex, { isFirst, isLast }) => {
                if (step.type === "reasoning") {
                  const stepKey = step.reasoning.createdAt ?? `${blockIndex}-${stepIndex}`;
                  return (
                    <ReasoningStepPart
                      key={stepKey}
                      reasoning={step.reasoning}
                      collapsedAdaptiveWidth={enableAdaptiveWidth}
                      isFirst={isFirst}
                      isLast={isLast}
                    />
                  );
                }

                const stepKey = `${step.tool.interactionId ?? step.tool.toolCallId}-${step.index}`;
                return (
                  <div key={stepKey} className="relative pr-6">
                    <ToolContextButton index={step.index} />
                    <ToolStepPart
                      tool={step.tool}
                      loading={loading && !step.tool.retired && step.tool.output.length === 0}
                      onToolApproval={onToolApproval}
                      isFirst={isFirst}
                      isLast={isLast}
                    />
                  </div>
                );
              }}
            />
          );
        }

        return (
          <React.Fragment key={`content-${block.index}`}>
            {renderContentPart(block.part, t, loading, onClickCitation)}
          </React.Fragment>
        );
      })}
    </>
  );
});

interface MessagePartProps {
  part: UIMessagePart;
  loading?: boolean;
  onToolApproval?: (toolCallId: string, approved: boolean, reason: string, answer?: string) => void | Promise<void>;
  onClickCitation?: (id: string) => void;
}

export function MessagePart({ part, loading, onToolApproval, onClickCitation }: MessagePartProps) {
  return (
    <MessageParts
      parts={[part]}
      loading={loading}
      onToolApproval={onToolApproval}
      onClickCitation={onClickCitation}
    />
  );
}
