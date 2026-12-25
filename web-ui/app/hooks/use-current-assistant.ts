import * as React from "react";

import { useSettingsStore } from "~/stores";
import type { AssistantProfile, Settings } from "~/types";

export interface UseCurrentAssistantResult {
  settings: Settings | null;
  assistants: AssistantProfile[];
  currentAssistantId: string | null;
  currentAssistant: AssistantProfile | null;
}

// Scope input controls to the chat preset without changing the new-chat default.
export const ChatPresetContext = React.createContext<string | null>(null);

export function useCurrentAssistant(): UseCurrentAssistantResult {
  const chatPreset = React.useContext(ChatPresetContext);
  const settings = useSettingsStore((state) => state.settings);

  const assistants = settings?.assistants ?? [];
  const currentAssistantId = chatPreset ?? settings?.assistantId ?? null;

  const currentAssistant = React.useMemo(() => {
    if (assistants.length === 0) {
      return null;
    }

    return (
      assistants.find((assistant) => assistant.id === currentAssistantId) ?? (chatPreset ? null : assistants[0] ?? null)
    );
  }, [assistants, currentAssistantId, chatPreset]);

  return {
    settings,
    assistants,
    currentAssistantId,
    currentAssistant,
  };
}
