import type { TokenUsage } from "./core";
import type { UIMessageAnnotation } from "./annotations";
import type { ConversationConfig } from "./conversation";
import type { ModelSnapshot, ReplyMark } from "./message";
import type { UIMessagePart } from "./parts";

export interface ConversationListDto {
  id: string;
  assistantId: string;
  title: string;
  isPinned: boolean;
  folderId?: string | null;
  createAt: number;
  updateAt: number;
  isGenerating: boolean;
}

/**
 * Global folder directory
 * @see app/src/main/java/me/rerere/rikkahub/web/dto/WebDto.kt - FolderDto
 */
export interface FolderDto {
  id: string;
  name: string;
  sortIndex: number;
  createAt: number;
}

/**
 * Folder list change event (pushed on the shared `/api/events` stream)
 * @see app/src/main/java/me/rerere/rikkahub/web/dto/WebDto.kt - FolderListEvent
 */
export interface FolderListEventDto {
  folders: FolderDto[];
}

export interface PagedResult<T> {
  items: T[];
  nextOffset?: number | null;
  hasMore: boolean;
}

export interface UploadedFileDto {
  id: number;
  url: string;
  fileName: string;
  mime: string;
  size: number;
}

export interface UploadFilesResponseDto {
  files: UploadedFileDto[];
}

export interface ConversationListInvalidateEventDto {
  type: "invalidate";
  timestamp: number;
}

/**
 * Message DTO (for API response)
 * @see app/src/main/java/me/rerere/rikkahub/web/dto/WebDto.kt - MessageDto
 */
export interface MessageDto {
  supplementIndices?: number[];
  attemptOnly?: boolean;
  id: string;
  role: string;
  parts: UIMessagePart[];
  annotations?: UIMessageAnnotation[];
  createdAt: string;
  finishedAt?: string | null;
  modelId?: string | null;
  modelSnapshot?: ModelSnapshot | null;
  marks?: ReplyMark[];
  lastSource?: string | null;
  usage?: TokenUsage | null;
  /** 模型实际生成耗时（毫秒），不含首 token 延迟、工具执行和审批等待 */
  generationTimeMs?: number | null;
  /** 最后一次请求自己的 usage；usage 是多步工具调用的累计值 */
  lastUsage?: TokenUsage | null;
  /** 这条消息累计请求了多少次模型 */
  stepCount?: number | null;
  translation?: string | null;
}

export interface MessageNodeDto {
  contextStatus?: MessageContextStatus | null;
  id: string;
  messages: MessageDto[];
  selectIndex: number;
  prefixVersion?: string;
  regenerateScope?: string | null;
}

export interface ToolContextStatus {
  index: number;
  name: string;
  representation: string;
  pinned: boolean;
  temporary: boolean;
  canTrim: boolean;
  tokens: number;
  ref: string;
  facts: string;
}

export interface MessageContextStatus {
  actions: string[];
  toolActions: Record<number, string[]>;
  trimCount: number;
  canRestore: boolean;
  protected: boolean;
  whole: boolean;
  messageId: string;
  version: string;
  body: string;
  bodyPinned: boolean;
  temporary: boolean;
  hasBody: boolean;
  editable: boolean;
  canSummarize: boolean;
  tools: ToolContextStatus[];
  handoffId: string | null;
  firstId: string | null;
  coveredCount: number;
  total: number;
  bodyTokens: number;
  summaryTokens: number | null;
  summary: string | null;
  excluded: boolean;
  exclusionHandoffs: number;
  origin?: "USER" | "DELEGATED" | "RUNTIME" | "AUTHORED" | null;
  delegated?: boolean;
}

export interface ContextPolicy {
  enabled: boolean;
  triggerTokens: number;
  strictInputTokens?: number | null;
  keepRecentAgentSteps: number;
  allowHandoff: boolean;
  targetPercent: number;
  expansionPercent: number;
}

export interface Handoff {
  version: string;
  id: string;
  parentId: string | null;
  handoff: string;
  automatic: boolean | null;
  messages: number;
  units: number;
  descendants: number;
  createdAt: number | null;
  inputTokens: number | null;
  outputTokens: number | null;
  durationMs: number | null;
}

export interface MaintenanceOptions {
  intent: "SMART" | "TRIM_ONLY" | "HANDOFF" | "CLEAN_TOOLS" | "FINISHED" | "TARGET";
  moveCompleted?: boolean;
  includeActivated?: boolean;
  includeRecent?: boolean;
  toolsOnly?: boolean;
  scope: "AUTO" | "ALL" | "BEFORE" | "MESSAGE" | "PHASE" | "BATCHES";
  goal: "AUTO" | "RELEASE" | "SIZE" | "MAX";
  messageId?: string;
  throughParts?: number;
  keepTurns?: number;
  keepSteps?: number;
  tokens?: number;
  protectActive?: boolean;
  includeAttachments?: boolean;
  protect: string[];
  focus?: string;
}

export interface MaintenancePreview {
  lastDeferred?: string | null;
  readBack: boolean;
  indexedCalls: number;
  target?: number | null;
  limitation?: string | null;
  tools?: {
    mandatory: number;
    activated: number;
    activatedTokens: number;
    working: number;
    other: number;
    releasable: number;
    arguments: number;
    results: number;
    references: number;
    fallback: number;
  } | null;
  feedback?: {
    preference: number;
    percent: number;
    samples: number;
    trusted: number;
    hits: number;
  } | null;
  version: string;
  reason: string;
  before: number;
  estimatedNetTokens: number;
  shortfall: number | null;
  requiresModel: boolean;
  canApply: boolean;
  reused: number;
  summaryInput: number | null;
  attachments: number;
  counts: Record<string, number>;
  rows: {
    messageId: string;
    number: number;
    phase: boolean;
    cuts: number[];
    trim: number;
    handoff: number;
    references: number;
    folded: number;
    indexed: number;
    retainedTools: Record<string, number>;
  }[];
}

export interface MaintenanceRecord {
  summaryCalls?: number | null;
  manualIntent?: string | null;
  indexed?: number | null;
  folded?: number | null;
  estimatedNetTokens?: number | null;
  attachments?: number;
  shortfall?: number | null;
  time: number;
  reason: string;
  result: string;
  before: number;
  afterTrim: number;
  after: number;
  target: number;
  recentTokens: number;
  protectedCount: number;
  batches: number;
  candidateGroups: number;
  trimmed: number;
  elapsedMs: number;
  softRelaxed: boolean;
}

export interface ConversationDto {
  replyMessageId?: string | null;
  replyAction?: "NONE" | "APPROVAL" | "HANDOVER" | "CONTINUE" | "EXCLUDED" | "SELECT_MODEL" | null;
  contextPolicy?: ContextPolicy;
  handoffs?: Handoff[];
  maintenance?: MaintenanceRecord[];
  maintenanceFollowUp?: { cacheRead: number | null; historyReads: number | null } | null;
  selectionStateVersion?: string;
  id: string;
  assistantId: string;
  title: string;
  messages: MessageNodeDto[];
  chatSuggestions: string[];
  isPinned: boolean;
  customSystemPrompt?: string | null;
  config?: ConversationConfig | null;
  workspaceCwd?: string | null;
  folderId?: string | null;
  createAt: number;
  updateAt: number;
  isGenerating: boolean;
  stopTarget?: string | null;
}

interface ConversationRevision {
  incarnation: number;
  commitSeq: number;
}

export interface ConversationSnapshotEventDto extends ConversationRevision {
  type: "snapshot";
  conversation: ConversationDto;
  preview: MessagePreviewEventDto | null;
  failed: boolean;
  serverTime: number;
}

export interface MessagePreviewEventDto extends ConversationRevision {
  type: "message_preview";
  turnId: string;
  nodeId: string;
  messageId: string;
  target: "APPEND" | "BRANCH" | "REPLACE";
  message: MessageDto;
}

export interface NodeCommitEventDto extends ConversationRevision {
  type: "node_commit";
  prevCommitSeq: number;
  /** Complete header, but messages contains only replacements. */
  delta: ConversationDto;
  appended: MessageNodeDto[];
  removedNodeIds: string[];
  retainedContext: MessageContextStatus[];
  keepPreview: boolean;
  failed: boolean;
  serverTime: number;
}

export interface ReplyActionEventDto extends ConversationRevision {
  type: "reply_action";
  replyAction: NonNullable<ConversationDto["replyAction"]>;
}

export interface OptionsChangedEventDto extends ConversationRevision {
  type: "options_changed";
}

export type ConversationStreamEvent =
  | OptionsChangedEventDto
  | ReplyActionEventDto
  | ConversationSnapshotEventDto
  | MessagePreviewEventDto
  | NodeCommitEventDto;

export interface MessageSearchResultDto {
  nodeId: string;
  messageId: string;
  conversationId: string;
  title: string;
  updateAt: number;
  snippet: string;
}
