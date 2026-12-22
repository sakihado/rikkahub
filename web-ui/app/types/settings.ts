/** Browser-visible display preferences only. */
export interface DisplaySetting {
  userNickname: string;
  userAvatar?: AssistantAvatar;
  showUserAvatar: boolean;
  showModelIcon?: boolean;
  showModelName: boolean;
  showTokenUsage: boolean;
  showThinkingContent: boolean;
  autoCloseThinking: boolean;
  codeBlockAutoWrap: boolean;
  showLineNumbers: boolean;
  enableLatexRendering: boolean;
  sendOnEnter: boolean;
  pasteLongTextAsFile: boolean;
  pasteLongTextThreshold: number;
}

export interface AssistantTag {
  id: string;
  name: string;
}

export interface AssistantAvatar {
  content: string | null;
  url: string | null;
}

export interface QuickMessage {
  id: string;
  title: string;
  content: string;
}

export interface ModeInjectionProfile {
  id: string;
  name: string;
  enabled?: boolean;
}

export interface LorebookProfile {
  id: string;
  name: string;
  description?: string;
  enabled?: boolean;
}

export interface AssistantProfile {
  id: string;
  chatModelId?: string | null;
  reasoningLevel?: string | null;
  enableWebSearch?: boolean;
  mcpServers?: string[];
  modeInjectionIds?: string[];
  lorebookIds?: string[];
  name: string;
  avatar?: AssistantAvatar;
  useAssistantAvatar?: boolean;
  tags: string[];
  quickMessageIds?: string[];
}

export interface McpToolOption {
  enable: boolean;
}

export interface McpCommonOptions {
  enable: boolean;
  name: string;
  tools: McpToolOption[];
}

export interface McpServerConfig {
  id: string;
  commonOptions: McpCommonOptions;
}

export type ModelType = "CHAT" | "IMAGE" | "EMBEDDING";
export type ModelAbility = "TOOL" | "REASONING";

export interface BuiltInTool {
  type: string;
}

export interface ProviderModel {
  id: string;
  modelId: string;
  displayName: string;
  type: ModelType;
  abilities?: ModelAbility[];
  tools?: BuiltInTool[];
}

export interface ProviderProfile {
  id: string;
  enabled: boolean;
  name: string;
  models: ProviderModel[];
}

export interface SearchServiceOption {
  id: string;
  type: string;
}

/**
 * Read-only projection streamed via SSE, not a settings write payload.
 * @see app/src/main/java/me/rerere/rikkahub/web/dto/WebSettingsDto.kt
 */
export interface Settings {
  webServerJwtEnabled: boolean;
  displaySetting: DisplaySetting;
  favoriteModels: string[];
  chatModelId: string;
  assistantId: string;
  providers: ProviderProfile[];
  assistants: AssistantProfile[];
  assistantTags: AssistantTag[];
  modeInjections?: ModeInjectionProfile[];
  lorebooks?: LorebookProfile[];
  mcpServers: McpServerConfig[];
  searchServices: SearchServiceOption[];
  quickMessages?: QuickMessage[];
  searchServiceSelected: number;
}
