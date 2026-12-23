import { useMutation } from "@tanstack/react-query";
import { LoaderCircle, PackageIcon } from "lucide-react";
import { useTranslation } from "react-i18next";

import { Button } from "~/components/ui/button";
import { Checkbox } from "~/components/ui/checkbox";
import { Popover, PopoverContent, PopoverTitle, PopoverTrigger } from "~/components/ui/popover";
import { useCurrentAssistant } from "~/hooks/use-current-assistant";
import { usePickerPopover } from "~/hooks/use-picker-popover";
import { extractErrorMessage } from "~/lib/error";
import api from "~/services/api";

import { PickerErrorAlert } from "./picker-error-alert";

export function QuickMessagePicker({ disabled }: { disabled: boolean }) {
  const { t } = useTranslation("input");
  const { currentAssistant, settings } = useCurrentAssistant();
  const messages = settings?.quickMessages?.filter((item) => item.content.trim());
  const { popoverProps, error, setError } = usePickerPopover(!disabled && !!currentAssistant);
  const update = useMutation({
    mutationFn: (body: { assistantId: string; quickMessageIds: string[] }) =>
      api.post("settings/assistant/quick-messages", body),
    onError: (err) => setError(extractErrorMessage(err, t("quick_messages.update_failed"))),
    onSuccess: () => setError(null),
  });
  if (!currentAssistant || !messages?.length) return null;
  const selected = new Set(currentAssistant.quickMessageIds);
  const title = t("quick_messages.title");
  return (
    <Popover {...popoverProps}>
      <PopoverTrigger asChild>
        <Button
          type="button"
          aria-label={title}
          title={title}
          variant="ghost"
          size="icon"
          disabled={disabled || update.isPending}
          className="size-8 rounded-full text-muted-foreground hover:text-foreground"
        >
          {update.isPending ? (
            <LoaderCircle className="size-4 animate-spin" />
          ) : (
            <PackageIcon className="size-4" />
          )}
        </Button>
      </PopoverTrigger>
      <PopoverContent
        side="top"
        align="end"
        className="w-[min(92vw,20rem)] max-h-64 overflow-y-auto space-y-3"
      >
        <PopoverTitle className="text-sm">{title}</PopoverTitle>
        <PickerErrorAlert error={error} />
        {messages.map((item) => (
          <label key={item.id} className="flex cursor-pointer items-center gap-3 text-sm">
            <Checkbox
              disabled={disabled || update.isPending}
              checked={selected.has(item.id)}
              onCheckedChange={(checked) => {
                const next = new Set(selected);
                if (checked) next.add(item.id);
                else next.delete(item.id);
                update.mutate({ assistantId: currentAssistant.id, quickMessageIds: [...next] });
              }}
            />
            <span className="truncate">{item.title.trim() || item.content}</span>
          </label>
        ))}
      </PopoverContent>
    </Popover>
  );
}
