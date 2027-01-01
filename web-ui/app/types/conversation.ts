import type { UIMessage } from "./message";

/**
 * Message node - container for message branching
 * @see app/src/main/java/me/rerere/rikkahub/data/model/Conversation.kt - MessageNode
 */
export interface MessageNode {
  id: string;
  messages: UIMessage[];
  selectIndex: number;
}

/**
 * 会话与草稿均使用后端解析的有效选择，客户端只提交单项操作。
 * @see app/src/main/java/me/rerere/rikkahub/data/model/ConversationConfig.kt - ConversationConfig
 */
export interface ConversationConfig {
  chatModelId?: string | null;
  reasoningLevel?: string | null;
  enableWebSearch?: boolean;
  /** 模型内置搜索，覆盖模型自身的开关 */
  builtInSearch?: boolean;
  mcpServers?: string[];
  searchServiceId?: string | null;
  quickMessageIds?: string[];
}

/**
 * Conversation
 * @see app/src/main/java/me/rerere/rikkahub/data/model/Conversation.kt - Conversation
 */
export interface Conversation {
  id: string;
  assistantId: string;
  title: string;
  messageNodes: MessageNode[];
  chatSuggestions: string[];
  isPinned: boolean;
  customSystemPrompt?: string | null;
  config?: ConversationConfig | null;
  /** Absolute path inside the workspace rootfs */
  workspaceCwd?: string | null;
  /** 所属项目，null 表示未归入任何文件夹 */
  folderId?: string | null;
  createAt: number;
  updateAt: number;
}

export type ReasoningLevel = "off" | "auto" | "low" | "medium" | "high" | "xhigh" | "max";

export interface ReasoningOptions {
  selected: ReasoningLevel;
  enabled: boolean;
  declared: string[] | null;
  choices: ReasoningLevel[];
  requested: Record<string, string>;
  equivalents: ReasoningLevel[];
  overridden: boolean;
  protected: boolean;
}

export interface SearchPlan {
  delivery: "OFF" | "EXTERNAL" | "NATIVE" | "MIXED" | "SEPARATE" | "SEARCH_ONLY"
    | "KEEP_FUNCTIONS" | "UNSUPPORTED" | "NEEDS_FUNCTIONS" | "SERVICE_UNAVAILABLE";
  suppressed: string[];
}

/** Remote allowlist of PublicOptions; never accept a provider definition from this endpoint. */
export interface ConversationOptions {
  selected: ConversationConfig;
  manual: string[];
  canGenerate: boolean;
  modelUnavailable: boolean;
  requiresMigration: boolean;
  supportsBuiltInSearch: boolean;
  builtInSearch: boolean;
  externalSearch: boolean;
  searchUnavailable?: string | null;
  nextSearch: SearchPlan;
  runningSearch?: SearchPlan | null;
  exposedServers: string[];
  availableModels: string[];
  nextReasoning?: ReasoningOptions | null;
  runningReasoning?: ReasoningOptions | null;
}
