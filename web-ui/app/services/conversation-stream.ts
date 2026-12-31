import { sse, type SSECallbacks } from "./api";
import type {
  ConversationDto,
  ConversationStreamEvent,
  MessageNodeDto,
  MessagePreviewEventDto,
  NodeCommitEventDto,
} from "../types/dto";

export interface ConversationState {
  incarnation: number;
  commitSeq: number;
  conversation: ConversationDto;
  preview: MessagePreviewEventDto | null;
}

/** Freeze the stop path in the same render as the button. A reconnect may already show
 * another execution when the old click is delivered. Never fall back to a bare chat ID. */
export function observedStopPath(id: string | null, shown: ConversationDto | null): string | null {
  if (!id || shown?.id !== id || !shown.isGenerating || !shown.stopTarget) return null;
  return `conversations/${id}/stop?target=${encodeURIComponent(shown.stopTarget)}`;
}

function validNode(node: MessageNodeDto) {
  const selected = node.messages[node.selectIndex];
  return !!selected && (!node.contextStatus || node.contextStatus.messageId === selected.id);
}

function applyCommit(base: ConversationDto, event: NodeCommitEventDto): ConversationDto | null {
  const removed = new Set(event.removedNodeIds);
  const changes = new Map(event.delta.messages.map((node) => [node.id, node]));
  const statuses = new Map(event.retainedContext.map((s) => [s.messageId, s]));
  const structural = removed.size > 0 || event.appended.length > 0;
  if (
    event.delta.id !== base.id ||
    removed.size !== event.removedNodeIds.length ||
    changes.size !== event.delta.messages.length ||
    statuses.size !== event.retainedContext.length
  )
    return null;

  const messages: MessageNodeDto[] = [];
  const ids = new Set(base.messages.map((node) => node.id));
  for (const node of base.messages) {
    if (removed.delete(node.id)) continue;
    const replacement = changes.get(node.id);
    if (replacement) {
      if (!validNode(replacement)) return null;
      messages.push(replacement);
      changes.delete(node.id);
    } else if (structural || event.retainedContext.length > 0) {
      // Retained rows need fresh command versions, not copies of their message bodies.
      const id = node.messages[node.selectIndex].id;
      const contextStatus = statuses.get(id);
      if (!contextStatus) return null;
      messages.push({ ...node, contextStatus });
      statuses.delete(id);
    } else {
      messages.push(node);
    }
  }
  if (removed.size || changes.size || statuses.size) return null;
  for (const node of event.appended) {
    if (ids.has(node.id) || !validNode(node)) return null;
    ids.add(node.id);
    messages.push(node);
  }
  return { ...event.delta, messages };
}

function validPreview(state: ConversationState, frame: MessagePreviewEventDto) {
  if (
    frame.incarnation !== state.incarnation ||
    frame.commitSeq !== state.commitSeq ||
    frame.messageId !== frame.message.id ||
    frame.message.role !== "ASSISTANT"
  )
    return false;
  const target = state.conversation.messages.find((node) => node.id === frame.nodeId);
  if (frame.target === "REPLACE")
    return target?.messages[target.selectIndex]?.id === frame.messageId;
  if (frame.target === "BRANCH")
    return !!target && !target.messages.some((m) => m.id === frame.messageId);
  return frame.target === "APPEND" && !target;
}

/** A null result invalidates the whole connection. No partial application or replay. */
export function reduceConversation(
  base: ConversationState | null,
  event: ConversationStreamEvent,
): ConversationState | null {
  const { incarnation, commitSeq } = event;
  if (!Number.isSafeInteger(incarnation) || !Number.isSafeInteger(commitSeq) || commitSeq < 0)
    return null;
  if (event.type === "snapshot") {
    const next = {
      incarnation,
      commitSeq,
      conversation: event.conversation,
      preview: event.preview,
    };
    return !event.preview || validPreview(next, event.preview) ? next : null;
  }
  if (!base || incarnation !== base.incarnation) return null;
  if (event.type === "options_changed") return commitSeq === base.commitSeq ? base : null;
  if (event.type === "reply_action") {
    if (commitSeq !== base.commitSeq) return null;
    return { ...base, conversation: { ...base.conversation, replyAction: event.replyAction } };
  }
  if (event.type === "message_preview") {
    const old = base.preview;
    if (
      old &&
      (old.turnId !== event.turnId ||
        old.nodeId !== event.nodeId ||
        old.messageId !== event.messageId)
    )
      return null;
    return validPreview(base, event) ? { ...base, preview: event } : null;
  }
  if (
    event.type !== "node_commit" ||
    base.commitSeq !== event.prevCommitSeq ||
    commitSeq !== base.commitSeq + 1
  )
    return null;
  const conversation = applyCommit(base.conversation, event);
  if (!conversation) return null;
  const preview = event.keepPreview && base.preview ? { ...base.preview, commitSeq } : null;
  const next = { incarnation, commitSeq, conversation, preview };
  return !preview || validPreview(next, preview) ? next : null;
}

/** Only the timeline sees this overlay. Never export it or feed it back into a commit. */
export function displayNodes({ conversation, preview }: ConversationState): MessageNodeDto[] {
  const nodes = conversation.messages;
  if (!preview) return nodes;
  const { nodeId, message, target } = preview;
  if (target === "APPEND") return [...nodes, { id: nodeId, messages: [message], selectIndex: 0 }];
  return nodes.map((node) => {
    if (node.id !== nodeId) return node;
    const messages = [...node.messages];
    const selectIndex = target === "BRANCH" ? messages.length : node.selectIndex;
    messages[selectIndex] = message;
    return {
      ...node,
      messages,
      selectIndex,
      contextStatus: target === "BRANCH" ? null : node.contextStatus,
    };
  });
}

type OpenStream = (
  url: string,
  callbacks: SSECallbacks<ConversationStreamEvent>,
  options: { signal: AbortSignal },
) => Promise<void>;

export function subscribeConversation(
  id: string,
  receive: (state: ConversationState, event: Exclude<ConversationStreamEvent, { type: "options_changed" }>) => void,
  reset: (error?: Error) => void,
  open: OpenStream = sse,
  draftQuery = "",
  optionsChanged?: (conversation: ConversationDto) => void,
) {
  let controller: AbortController;
  let retry: ReturnType<typeof setTimeout> | undefined;

  function connect(reconnecting = false) {
    const active = new AbortController();
    controller = active;
    const { signal } = active;
    // Reduce synchronously: multiple SSE frames can arrive in one React batch.
    let state: ConversationState | null = null;
    function reconnect(delay: number, error?: Error) {
      if (signal.aborted) return;
      active.abort();
      state = null;
      reset(error);
      retry = setTimeout(() => connect(true), delay);
    }
    void open(
      `conversations/${id}/stream${draftQuery || (reconnecting ? "?reconnect=true" : "")}`,
      {
        onMessage: ({ event, data }) => {
          if (signal.aborted) return;
          const next = data?.type === event ? reduceConversation(state, data) : null;
          if (!next || next.conversation.id !== id) {
            reconnect(state ? 0 : 1000);
            return;
          }
          state = next;
          if (data.type === "options_changed") {
            optionsChanged?.(next.conversation);
            return;
          }
          receive(next, data);
        },
        onError: (error) => reconnect(1000, error),
        onClose: () => reconnect(1000),
      },
      { signal },
    );
  }
  connect();
  return () => {
    clearTimeout(retry);
    controller.abort();
  };
}
