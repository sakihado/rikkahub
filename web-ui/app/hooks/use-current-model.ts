import * as React from "react";

import { useQuery } from "@tanstack/react-query";
import api from "~/services/api";
import { useCurrentAssistant } from "~/hooks/use-current-assistant";
import type { ConversationDto, ConversationOptions, ProviderModel, ProviderProfile } from "~/types";

export interface UseCurrentModelResult {
  currentModelId: string | null;
  currentModel: ProviderModel | null;
  currentProvider: ProviderProfile | null;
}

/** 会话开始后用会话上固定的模型，否则用助手当前的模型 */
export function useCurrentModel(
  conversation?: ConversationDto | null,
  draftAssistantId?: string | null,
): UseCurrentModelResult {
  const { settings, currentAssistant } = useCurrentAssistant();

  const presetId = conversation?.assistantId ?? draftAssistantId;
  const preset = presetId ? settings?.assistants.find((item) => item.id === presetId) : currentAssistant;
  const modelId = conversation
    ? conversation.config?.chatModelId
    : preset ? preset.chatModelId ?? settings?.chatModelId : null;

  return React.useMemo(() => {
    if (settings && modelId) {
      for (const provider of settings.providers) {
        const model = provider.models.find((item) => item.id === modelId);
        if (model) return { currentModelId: model.id, currentModel: model, currentProvider: provider };
      }
    }

    return {
      currentModelId: null,
      currentModel: null,
      currentProvider: null,
    };
  }, [modelId, settings]);
}

/** Only query while a picker is open. Config-only commits keep message bodies and previews intact. */
export function useConversationOptions(conversation: ConversationDto | null, open: boolean) {
  const { settings } = useCurrentAssistant();
  const { data, refetch } = useQuery({
    queryKey: ["conversation-options", conversation?.id, conversation?.assistantId, conversation?.config],
    enabled: open && !!conversation,
    queryFn: ({ signal }) => api.get<ConversationOptions>(`conversations/${conversation!.id}/options`, { signal }),
  });
  const previous = React.useRef(settings);
  React.useEffect(() => {
    if (open && conversation && previous.current !== settings) void refetch();
    previous.current = settings;
  }, [settings, open, conversation, refetch]);
  return data;
}
