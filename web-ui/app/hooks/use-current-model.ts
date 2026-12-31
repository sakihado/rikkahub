import * as React from "react";

import { type QueryClient, useQuery } from "@tanstack/react-query";
import api from "~/services/api";
import { useCurrentAssistant } from "~/hooks/use-current-assistant";
import type { ConversationDto, ConversationOptions, ProviderModel, ProviderProfile } from "~/types";

export interface UseCurrentModelResult {
  currentModelId: string | null;
  currentModel: ProviderModel | null;
  currentProvider: ProviderProfile | null;
}

/** Even a blank draft gets its selection from the handshake. Never guess it from a preset. */
export function useCurrentModel(conversation?: ConversationDto | null): UseCurrentModelResult {
  const { settings } = useCurrentAssistant();
  // Observe the input's query without opening another request. A catalogue match alone
  // doesn't establish that the conversation's original channel is still available.
  const options = useConversationOptions(conversation ?? null, false);
  const modelId = options?.canGenerate && options.selected.chatModelId === conversation?.config?.chatModelId
    ? options.selected.chatModelId
    : null;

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

export function conversationOptionsKey(chat: ConversationDto | null) {
  return ["conversation-options", chat?.id, chat?.assistantId, chat?.config, chat?.stopTarget ?? null] as const;
}

export function refreshConversationOptions(client: QueryClient, chat: ConversationDto) {
  const filter = { queryKey: conversationOptionsKey(chat), exact: true };
  // An initial read can still be in flight, with no data yet for invalidateQueries to replace.
  void client.cancelQueries(filter);
  return client.invalidateQueries(filter);
}

/** The input and open pickers refresh this query; display-only observers share the cached result. */
export function useConversationOptions(conversation: ConversationDto | null, open: boolean) {
  const { settings } = useCurrentAssistant();
  const { data, refetch } = useQuery({
    queryKey: conversationOptionsKey(conversation),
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
