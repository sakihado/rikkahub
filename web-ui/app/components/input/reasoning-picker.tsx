import * as React from "react";

import { useMutation } from "@tanstack/react-query";
import {
  Brain,
  BrainCircuit,
  ChevronDown,
  Lightbulb,
  LightbulbOff,
  LoaderCircle,
  Sparkles,
} from "lucide-react";
import { Slider as SliderPrimitive } from "radix-ui";
import { useTranslation } from "react-i18next";

import { useCurrentAssistant } from "~/hooks/use-current-assistant";
import { useConversationOptions } from "~/hooks/use-current-model";
import { usePickerPopover } from "~/hooks/use-picker-popover";
import { extractErrorMessage } from "~/lib/error";
import { cn } from "~/lib/utils";
import api from "~/services/api";
import type { ConversationDto, ReasoningLevel, ReasoningOptions } from "~/types";
import { Button } from "~/components/ui/button";
import { Popover, PopoverContent, PopoverTrigger } from "~/components/ui/popover";

import { PickerErrorAlert } from "./picker-error-alert";

// Thumb size in px, keep in sync with `size-7` on the thumb below
const THUMB_SIZE = 28;

interface ReasoningPreset {
  key: ReasoningLevel;
  label: string;
  description: string;
}

export interface ReasoningPickerButtonProps {
  disabled?: boolean;
  className?: string;
  conversation?: ConversationDto | null;
}

function ReasoningDetails({ value, label }: { value: ReasoningOptions; label: string }) {
  const { t } = useTranslation("input");
  const fields = Object.entries(value.requested).map(([k, v]) => `${k}=${v}`);
  return (
    <div className="space-y-1 text-xs break-words text-muted-foreground">
      <div>{label} · {t(`reasoning.presets.${value.selected}.label`)}</div>
      <div>{fields.join(", ") || t("reasoning.omitted")}</div>
      {value.overridden && <div>{t("reasoning.overridden")}</div>}
      {value.protected && <div>{t("reasoning.protected")}</div>}
    </div>
  );
}

function ReasoningIcon({ level, className }: { level: ReasoningLevel; className?: string }) {
  const props = { className: cn("size-4", className) };
  switch (level) {
    case "off":
      return <LightbulbOff {...props} />;
    case "auto":
      return <Sparkles {...props} />;
    case "low":
      return <Lightbulb {...props} />;
    case "medium":
      return <Lightbulb {...props} />;
    case "high":
      return <BrainCircuit {...props} />;
    case "xhigh":
      return <Brain {...props} />;
    case "max":
      return <Brain {...props} />;
  }
}

function ReasoningSlider({
  levels,
  value,
  disabled,
  onValueChange,
  onValueCommit,
}: {
  levels: ReasoningLevel[];
  value: number;
  disabled?: boolean;
  onValueChange: (index: number) => void;
  onValueCommit: (index: number) => void;
}) {
  const max = levels.length - 1;
  return (
    <SliderPrimitive.Root
      value={[value]}
      min={0}
      max={max}
      step={1}
      disabled={disabled}
      onValueChange={([index]) => onValueChange(index)}
      onValueCommit={([index]) => onValueCommit(index)}
      className="relative flex h-7 w-full touch-none items-center select-none data-[disabled]:opacity-50"
    >
      <SliderPrimitive.Track className="relative h-7 w-full grow overflow-hidden rounded-full bg-muted">
        {/* Match the thumb's right edge, including its inset at both ends. */}
        <span
          aria-hidden="true"
          className="absolute left-0 h-full rounded-r-lg bg-primary/75"
          style={{ width: `calc(${THUMB_SIZE}px + (100% - ${THUMB_SIZE}px) * ${value / max})` }}
        />
        {/* Tick dots inside the track, aligned with thumb travel positions */}
        {levels.map((level, i) => (
          <span
            key={level}
            className={cn(
              "pointer-events-none absolute top-1/2 size-1.5 -translate-x-1/2 -translate-y-1/2 rounded-full",
              i <= value ? "bg-primary-foreground/60" : "bg-foreground/25",
            )}
            style={{ left: `calc(${THUMB_SIZE / 2}px + (100% - ${THUMB_SIZE}px) * ${i / max})` }}
          />
        ))}
      </SliderPrimitive.Track>
      <SliderPrimitive.Thumb className="block size-7 shrink-0 rounded-lg border-2 border-primary bg-background shadow-md ring-ring/50 transition-[box-shadow] hover:ring-4 focus-visible:ring-4 focus-visible:outline-hidden disabled:pointer-events-none" />
    </SliderPrimitive.Root>
  );
}

export function ReasoningPickerButton({
  disabled = false,
  className,
  conversation = null,
}: ReasoningPickerButtonProps) {
  const { t } = useTranslation("input");
  const { settings } = useCurrentAssistant();
  const options = useConversationOptions(conversation, false);
  const next = options?.nextReasoning;
  const running = conversation?.isGenerating ? options?.runningReasoning : null;
  const config = conversation?.config ?? null;

  const canInspect = Boolean(settings && config && !disabled);
  const levels = next?.choices ?? [];
  const canReasoning = Boolean(next && next.selected === config?.reasoningLevel && levels.includes(next.selected));
  const canEdit = canInspect && canReasoning && !conversation?.isGenerating;
  const canOpen = canInspect && Boolean(running || canReasoning);
  const { open, error, setError, popoverProps } = usePickerPopover(canOpen);

  const reasoningPresets = React.useMemo<ReasoningPreset[]>(
    () => [
      {
        key: "off",
        label: t("reasoning.presets.off.label"),
        description: t("reasoning.presets.off.description"),
      },
      {
        key: "auto",
        label: t("reasoning.presets.auto.label"),
        description: t("reasoning.presets.auto.description"),
      },
      {
        key: "low",
        label: t("reasoning.presets.low.label"),
        description: t("reasoning.presets.low.description"),
      },
      {
        key: "medium",
        label: t("reasoning.presets.medium.label"),
        description: t("reasoning.presets.medium.description"),
      },
      {
        key: "high",
        label: t("reasoning.presets.high.label"),
        description: t("reasoning.presets.high.description"),
      },
      {
        key: "xhigh",
        label: t("reasoning.presets.xhigh.label"),
        description: t("reasoning.presets.xhigh.description"),
      },
      {
        key: "max",
        label: t("reasoning.presets.max.label"),
        description: t("reasoning.presets.max.description"),
      },
    ],
    [t],
  );

  const currentLevel = next?.selected ?? "auto";
  const currentIndex = Math.max(0, levels.indexOf(currentLevel));

  const [localIndex, setLocalIndex] = React.useState(currentIndex);

  React.useEffect(() => {
    setLocalIndex(currentIndex);
  }, [currentIndex, next]);

  React.useEffect(() => {
    if (!canOpen) popoverProps.onOpenChange(false);
  }, [canOpen]);

  React.useEffect(() => {
    if (open) {
      setLocalIndex(currentIndex);
    }
  }, [open]);

  const updateReasoningLevelMutation = useMutation({
    mutationFn: async ({ reasoningLevel }: { reasoningLevel: ReasoningLevel }) => {
      if (canEdit && conversation) await api.post(`conversations/${conversation.id}/config`, { reasoningLevel });
    },
    onError: (updateError) => {
      setError(extractErrorMessage(updateError, t("reasoning.update_failed")));
      setLocalIndex(currentIndex);
    },
    onSuccess: () => setError(null),
  });

  const loading = updateReasoningLevelMutation.isPending;
  const localLevel = running?.selected ?? levels[localIndex] ?? currentLevel;
  const localPreset = reasoningPresets.find((p) => p.key === localLevel) ?? reasoningPresets[1];

  if (!running && !canReasoning) return null;

  return (
    <Popover {...popoverProps}>
      <PopoverTrigger asChild>
        <Button
          type="button"
          variant="ghost"
          size="sm"
          disabled={!canOpen || loading}
          className={cn(
            "h-8 rounded-full px-2.5 text-sm font-normal text-muted-foreground hover:text-foreground",
            className,
          )}
        >
          <ReasoningIcon level={localLevel} className="size-3.5" />
          <span className="hidden sm:block">{localPreset.label}</span>
          <span className="hidden sm:block">
            {loading ? (
              <LoaderCircle className="size-3.5 animate-spin" />
            ) : (
              <ChevronDown className="size-3.5" />
            )}
          </span>
        </Button>
      </PopoverTrigger>

      <PopoverContent side="top" sideOffset={8} align="end" className="w-[min(92vw,20rem)] space-y-3 px-4 py-4">
        <PickerErrorAlert error={error} />

        {running && <ReasoningDetails value={running} label={t("reasoning.running")} />}
        {canReasoning && next && <ReasoningDetails value={next} label={t("reasoning.next")} />}
        {canEdit && next && <>
          <p className="text-xs text-muted-foreground">
            {next.declared == null ? t("reasoning.unknown") : next.declared.join(", ") || t("reasoning.empty")}
          </p>
          {levels.length > 1 ? (
            <ReasoningSlider
              levels={levels}
              value={localIndex < levels.length ? localIndex : currentIndex}
              disabled={disabled || loading}
              onValueChange={setLocalIndex}
              onValueCommit={(index) => {
                const reasoningLevel = levels[index];
                if (!canEdit || !reasoningLevel || reasoningLevel === currentLevel) return;
                updateReasoningLevelMutation.mutate({ reasoningLevel });
              }}
            />
          ) : <p className="text-xs">{t("reasoning.fixed")}</p>}

          {/* Current preset hint */}
          <div className="text-xs text-muted-foreground">
            <span className="font-medium text-foreground">{localPreset.label}</span>
            {localLevel === next.selected && next.equivalents.length > 1 && (
              <span> · {t("reasoning.folded", { levels: next.equivalents.map((k) => t(`reasoning.presets.${k}.label`)).join(", ") })}</span>
            )}
          </div>
        </>}
      </PopoverContent>
    </Popover>
  );
}
