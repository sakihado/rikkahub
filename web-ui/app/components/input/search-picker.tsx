import * as React from "react";

import { useMutation } from "@tanstack/react-query";
import type { TFunction } from "i18next";
import { Check, Earth, LoaderCircle, Search } from "lucide-react";
import { useTranslation } from "react-i18next";

import { useCurrentAssistant } from "~/hooks/use-current-assistant";
import { useConversationOptions } from "~/hooks/use-current-model";
import { usePickerPopover } from "~/hooks/use-picker-popover";
import { extractErrorMessage } from "~/lib/error";
import { cn } from "~/lib/utils";
import api from "~/services/api";
import type { ConversationDto, SearchPlan, SearchServiceOption } from "~/types";
import { AIIcon } from "~/components/ui/ai-icon";
import { Button } from "~/components/ui/button";
import {
  Popover,
  PopoverContent,
  PopoverTitle,
  PopoverTrigger,
} from "~/components/ui/popover";
import { Switch } from "~/components/ui/switch";

import { PickerErrorAlert } from "./picker-error-alert";

export function SearchHint({ plan, running = false }: { plan: SearchPlan; running?: boolean }) {
  const { t } = useTranslation("input");
  const value = t(`search.delivery.${plan.delivery}`);
  return (
    <p className="text-muted-foreground text-xs">
      {t(running ? "search.running" : "search.next", { value })}
      {plan.suppressed.length > 0 && ` · ${t("search.suppressed", { value: plan.suppressed.join(", ") })}`}
    </p>
  );
}

const SEARCH_SERVICE_LABELS: Record<string, string> = {
  bing_local: "Bing",
  rikkahub: "RikkaHub",
  zhipu: "智谱",
  tavily: "Tavily",
  exa: "Exa",
  searxng: "SearXNG",
  linkup: "LinkUp",
  brave: "Brave",
  metaso: "秘塔",
  ollama: "Ollama",
  perplexity: "Perplexity",
  firecrawl: "Firecrawl",
  jina: "Jina",
  bocha: "博查",
};

export interface SearchPickerButtonProps {
  disabled?: boolean;
  className?: string;
  conversation?: ConversationDto | null;
}

function getServiceType(service: SearchServiceOption): string | null {
  if (typeof service.type !== "string") {
    return null;
  }

  const value = service.type.trim().toLowerCase();
  return value.length > 0 ? value : null;
}

function getServiceLabel(service: SearchServiceOption, t: TFunction): string {
  const type = getServiceType(service);
  if (!type) {
    return t("search.default_service_label");
  }

  return SEARCH_SERVICE_LABELS[type] ?? type;
}

export function SearchPickerButton({
  disabled = false,
  className,
  conversation = null,
}: SearchPickerButtonProps) {
  const { t } = useTranslation("input");
  const { settings } = useCurrentAssistant();
  const config = conversation?.config ?? null;

  const canUse = Boolean(config && settings);
  const { error, setError, popoverProps } = usePickerPopover(canUse);

  const options = useConversationOptions(conversation, canUse);
  const builtInSearchEnabled = config?.builtInSearch === true;
  const searchEnabled = config?.enableWebSearch === true;
  const currentService = settings?.searchServices?.find((item) => item.id === config?.searchServiceId) ?? null;
  const checked = options?.externalSearch || options?.builtInSearch;

  React.useEffect(() => {
    if (!canUse) {
      popoverProps.onOpenChange(false);
    }
  }, [canUse]);

  const selectMode = useMutation({
    mutationFn: async (mode: "off" | "external" | "builtin") => {
      if (conversation) {
        await api.post(`conversations/${conversation.id}/config`, {
          enableWebSearch: mode === "external",
          builtInSearch: mode === "builtin",
        });
      }
    },
    onError: (toggleError) => {
      setError(extractErrorMessage(toggleError, t("search.update_search_failed")));
    },
    onSuccess: () => setError(null),
  });

  const selectServiceMutation = useMutation({
    mutationFn: async (searchServiceId: string) => {
      if (conversation) await api.post(`conversations/${conversation.id}/config`, { searchServiceId });
    },
    onError: (serviceError) => {
      setError(extractErrorMessage(serviceError, t("search.switch_service_failed")));
    },
    onSuccess: () => setError(null),
  });

  const loading = selectMode.isPending || selectServiceMutation.isPending;

  return (
    <Popover {...popoverProps}>
      <PopoverTrigger asChild>
        <Button
          type="button"
          aria-label={t("search.title")}
          title={t("search.title")}
          variant="ghost"
          size="sm"
          disabled={!canUse || loading}
          className={cn(
            "h-8 rounded-full px-2 text-muted-foreground hover:text-foreground",
            checked && "text-primary hover:bg-primary/10",
            className,
          )}
        >
          {selectMode.isPending ? (
            <LoaderCircle className="size-4 animate-spin" />
          ) : options?.externalSearch && currentService ? (
            <AIIcon
              name={getServiceLabel(currentService, t)}
              size={16}
              className="bg-transparent"
              imageClassName="h-full w-full"
            />
          ) : options?.builtInSearch ? (
            <Search className="size-4" />
          ) : (
            <Earth className="size-4" />
          )}
        </Button>
      </PopoverTrigger>

      <PopoverContent side="top" align="end" sideOffset={8} className="w-[min(92vw,20rem)] max-h-[var(--radix-popover-content-available-height)] overflow-y-auto space-y-3 p-4">
        <PopoverTitle className="text-sm">{t("search.title")}</PopoverTitle>

        <div className="space-y-3">
          <PickerErrorAlert error={error} />
          <p className="text-xs">{t("search.saved")}</p>
          {options?.runningSearch && <SearchHint plan={options.runningSearch} running />}
          {options?.nextSearch && <SearchHint plan={options.nextSearch} />}

          {options?.supportsBuiltInSearch || builtInSearchEnabled ? (
            <div className="flex items-center gap-3 py-1">
              <div className="flex size-8 shrink-0 items-center justify-center rounded-full bg-muted">
                <Search className="size-4" />
              </div>
              <div className="min-w-0 flex-1">
                <div className="text-sm font-medium">{t("search.builtin_title")}</div>
                <div className="text-muted-foreground text-xs">{t("search.builtin_desc")}</div>
              </div>
              <Switch
                checked={builtInSearchEnabled}
                disabled={disabled || loading}
                onCheckedChange={(nextChecked) => {
                  if (!canUse) return;
                  selectMode.mutate(nextChecked ? "builtin" : "off");
                }}
              />
            </div>
          ) : null}

          {!builtInSearchEnabled || !options?.builtInSearch ? (
            <>
              <div className="flex items-center gap-3 py-1">
                <div className="flex size-8 shrink-0 items-center justify-center rounded-full bg-muted">
                  <Earth className="size-4" />
                </div>
                <div className="min-w-0 flex-1">
                  <div className="text-sm font-medium">{t("search.web_title")}</div>
                  <div className="text-muted-foreground text-xs">
                    {options?.externalSearch ? t("search.status_enabled") : t("search.status_disabled")}
                  </div>
                </div>
                <Switch
                  checked={searchEnabled}
                  disabled={disabled || loading}
                  onCheckedChange={(nextChecked) => {
                    if (!canUse) return;
                    selectMode.mutate(nextChecked ? "external" : "off");
                  }}
                />
              </div>

              <div className="max-h-64 overflow-y-auto">
                {settings?.searchServices?.length ? (
                  <div className="space-y-1">
                    {settings.searchServices.map((service) => {
                      const selected = service.id === config?.searchServiceId;
                      const switching =
                        selectServiceMutation.isPending &&
                        selectServiceMutation.variables === service.id;

                      return (
                        <button
                          key={service.id}
                          type="button"
                          className={cn(
                            "hover:bg-muted flex w-full items-center gap-2 rounded-lg px-2 py-2 text-left transition",
                            selected && "bg-primary/5",
                          )}
                          disabled={disabled || loading}
                          onClick={() => {
                            if (!canUse || !settings || service.id === config?.searchServiceId)
                              return;
                            selectServiceMutation.mutate(service.id);
                          }}
                        >
                          <AIIcon
                            name={getServiceLabel(service, t)}
                            size={20}
                            className="bg-transparent"
                            imageClassName="h-full w-full"
                          />
                          <div className="min-w-0 flex-1">
                            <div className="truncate text-sm font-medium">
                              {getServiceLabel(service, t)}
                            </div>
                            <div className="text-muted-foreground truncate text-xs">
                              {getServiceType(service) ?? t("search.unknown")}
                            </div>
                          </div>
                          {switching ? <LoaderCircle className="size-3.5 animate-spin" /> : selected ? <Check className="size-3.5 text-primary" /> : null}
                        </button>
                      );
                    })}
                  </div>
                ) : (
                  <div className="px-2 py-4 text-center text-sm text-muted-foreground">
                    {t("search.empty")}
                  </div>
                )}
              </div>
            </>
          ) : (
            <div className="rounded-md border border-primary/20 bg-primary/5 px-3 py-2 text-xs text-primary">
              {t("search.builtin_notice")}
            </div>
          )}
        </div>
      </PopoverContent>
    </Popover>
  );
}
