import { QueryClient, QueryObserver } from "@tanstack/react-query";
import { conversationOptionsKey, refreshConversationOptions } from "../app/hooks/use-current-model";
import { createStore } from "zustand/vanilla";
import { createChatInputSlice } from "../app/stores/slices/chat-input-slice";
import type { AppStoreState } from "../app/stores/slices/types";
import assert from "node:assert/strict";
import { test } from "node:test";
import { setTimeout as wait } from "node:timers/promises";
import { sse, type SSECallbacks } from "../app/services/api";
import {
  displayNodes,
  observedStopPath,
  reduceConversation,
  subscribeConversation,
  type ConversationState,
} from "../app/services/conversation-stream";
import type {
  ConversationDto,
  ConversationSnapshotEventDto,
  ConversationStreamEvent,
  MessageContextStatus,
  MessageNodeDto,
  MessagePreviewEventDto,
  NodeCommitEventDto,
} from "../app/types/dto";

function status(messageId: string, version: string): MessageContextStatus {
  return {
    messageId,
    version,
    body: "ORIGINAL",
    bodyPinned: false,
    actions: ["PIN_BODY", "EXCLUDE", "PREVIEW", "SUMMARY"],
    toolActions: {},
    trimCount: 0,
    canRestore: false,
    protected: false,
    whole: false,
    temporary: false,
    hasBody: true,
    editable: true,
    canSummarize: true,
    tools: [],
    handoffId: null,
    firstId: null,
    coveredCount: 0,
    total: 1,
    bodyTokens: 1,
    summaryTokens: null,
    summary: null,
    excluded: false,
    exclusionHandoffs: 0,
  };
}

function node(id: string, text: string, version: string): MessageNodeDto {
  const messageId = `m-${id}`;
  return {
    id,
    selectIndex: 0,
    contextStatus: status(messageId, version),
    messages: [
      {
        id: messageId,
        role: id === "q" ? "USER" : "ASSISTANT",
        createdAt: "2026-01-01",
        parts: [{ type: "text", text }],
      },
    ],
  };
}
const question = node("q", "question", "v1");
const answer = node("a", "complete", "v4");
const initial: ConversationDto = {
  id: "chat",
  assistantId: "assistant",
  title: "first",
  messages: [question],
  isPinned: false,
  folderId: "folder",
  chatSuggestions: [],
  createAt: 1,
  updateAt: 2,
  isGenerating: true,
  handoffs: [],
  maintenance: [],
  contextPolicy: { enabled: true, triggerTokens: 2000, keepRecentAgentSteps: 4, allowHandoff: true, targetPercent: 75, expansionPercent: 0 },
};
const snapshot: ConversationSnapshotEventDto = {
  type: "snapshot",
  incarnation: 0,
  commitSeq: 1,
  conversation: initial,
  preview: null,
  failed: false,
  serverTime: 123,
};
const preview: MessagePreviewEventDto = {
  type: "message_preview",
  incarnation: 0,
  commitSeq: 1,
  turnId: "turn",
  nodeId: "a",
  messageId: "m-a",
  target: "APPEND",
  message: node("a", "streaming", "unused").messages[0],
};
const rename: NodeCommitEventDto = {
  type: "node_commit",
  incarnation: 0,
  prevCommitSeq: 1,
  commitSeq: 2,
  serverTime: 124,
  delta: { ...initial, title: "renamed", folderId: null, messages: [] },
  appended: [],
  removedNodeIds: [],
  retainedContext: [],
  keepPreview: true,
  failed: false,
};

function apply(base: ConversationState | null, event: ConversationStreamEvent) {
  const result = reduceConversation(base, event);
  assert.ok(result);
  return result;
}

test("stop targets follow snapshots and commits, never a new chat or a stale handler", () => {
  const render = (state: ConversationState) => observedStopPath(initial.id, state.conversation);
  const a = apply(null, { ...snapshot, conversation: { ...initial, stopTarget: "A" } });
  const delayed = render(a);
  const b = apply(a, { ...snapshot, conversation: { ...initial, stopTarget: "B" } });
  assert.equal(render(b), "conversations/chat/stop?target=B");
  assert.notDeepEqual(conversationOptionsKey(a.conversation), conversationOptionsKey(b.conversation));
  assert.deepEqual(conversationOptionsKey(b.conversation), conversationOptionsKey(apply(b, preview).conversation));
  assert.equal(delayed, "conversations/chat/stop?target=A");
  assert.equal(render(apply(b, preview)), render(b));
  assert.equal(render(apply(b, { ...rename, delta: { ...rename.delta, stopTarget: "C" } })),
    "conversations/chat/stop?target=C");
  assert.equal(observedStopPath("other", a.conversation), null);
  assert.equal(observedStopPath(initial.id, initial), null);
  assert.equal(observedStopPath(initial.id, { ...a.conversation, isGenerating: false }), null);
});

test("continuous header, checkpoint, terminal and removal commits equal full snapshots", () => {
  const base = apply(null, snapshot);
  const streaming = apply(base, preview);
  assert.equal(streaming.conversation, initial);
  assert.equal(streaming.commitSeq, 1);
  assert.equal(displayNodes(streaming).at(-1)?.messages[0], preview.message);
  const named = apply(streaming, rename);
  assert.equal(named.preview?.commitSeq, 2);
  assert.equal(displayNodes(named).length, 2);
  const step = node("a", "checkpoint", "v3");
  const retained = node("q", "question", "v3");
  const checkpoint = apply(named, {
    ...rename,
    prevCommitSeq: 2,
    commitSeq: 3,
    appended: [step],
    retainedContext: [status("m-q", "v3")],
    keepPreview: false,
  });
  const expected = { ...initial, title: "renamed", folderId: null, messages: [retained, step] };
  assert.deepEqual(checkpoint, apply(null, { ...snapshot, commitSeq: 3, conversation: expected }));
  assert.equal(checkpoint.conversation.messages[0].messages, question.messages);
  const next = apply(checkpoint, { ...preview, commitSeq: 3, target: "REPLACE" });
  assert.equal(displayNodes(next).length, 2);
  assert.equal(displayNodes(next)[1].messages[0], preview.message);
  assert.deepEqual(next.conversation, expected);
  const final = apply(next, {
    ...rename,
    prevCommitSeq: 3,
    commitSeq: 4,
    keepPreview: false,
    delta: { ...rename.delta, isGenerating: false, updateAt: 4, messages: [answer] },
  });
  const complete = { ...expected, isGenerating: false, updateAt: 4, messages: [retained, answer] };
  assert.deepEqual(final, apply(null, { ...snapshot, commitSeq: 4, conversation: complete }));
  assert.equal(reduceConversation(final, next.preview!), null);
  const removed = apply(final, {
    ...rename,
    prevCommitSeq: 4,
    commitSeq: 5,
    keepPreview: false,
    delta: { ...complete, messages: [] },
    removedNodeIds: ["q"],
    retainedContext: [status("m-a", "v5")],
  });
  assert.deepEqual(removed.conversation, { ...complete, messages: [node("a", "complete", "v5")] });
});

test("another original on the same answer refreshes retained versions without replacing unrelated bodies", () => {
  const initialState = apply(null, snapshot);
  const active = apply(initialState, {
    ...rename, appended: [answer], retainedContext: [status("m-q", "v2")], keepPreview: false,
  });
  const updated = apply(active, {
    ...rename, prevCommitSeq: 2, commitSeq: 3,
    delta: { ...rename.delta, messages: [node("a", "after supplement", "v3")] },
    retainedContext: [status("m-q", "v3")], keepPreview: false,
  });
  assert.equal(updated.conversation.messages[0].contextStatus?.version, "v3");
  assert.equal(updated.conversation.messages[0].messages, question.messages);
  assert.equal(updated.conversation.messages[1].contextStatus?.version, "v3");
});

test("a snapshot restores one active branch overlay without overwriting selected history", () => {
  const branch: MessagePreviewEventDto = {
    ...preview,
    target: "BRANCH",
    messageId: "alt",
    message: { ...preview.message, id: "alt" },
  };
  const conversation = { ...initial, messages: [question, answer] };
  const restored = apply(null, { ...snapshot, conversation, preview: branch });
  const visible = displayNodes(restored);
  assert.equal(visible[1].selectIndex, 1);
  assert.equal(visible[1].messages.length, 2);
  assert.equal(visible[1].contextStatus, null);
  assert.equal(conversation.messages[1].messages.length, 1);
  assert.deepEqual(apply(restored, { ...snapshot, incarnation: 1, conversation }).preview, null);
});

function subscribe(optionsChanged?: (chat: ConversationDto) => void) {
  const attempts: Array<{ signal: AbortSignal; callbacks: SSECallbacks<ConversationStreamEvent> }> =
    [];
  const seen: (ConversationState | null)[] = [];
  const stop = subscribeConversation(
    "chat",
    (state) => seen.push(state),
    () => seen.push(null),
    async (url, callbacks, { signal }) => {
      assert.equal(url, `conversations/chat/stream${attempts.length ? "?reconnect=true" : ""}`);
      attempts.push({ signal, callbacks });
    },
    "",
    optionsChanged,
  );
  function send(index: number, data: ConversationStreamEvent) {
    attempts[index].callbacks.onMessage({ event: data.type, data });
  }
  return { attempts, seen, stop, send };
}

test("every gap, incarnation change and missing target drops the overlay and requests a new snapshot", async () => {
  const invalid: ConversationStreamEvent[] = [
    { ...rename, prevCommitSeq: 2, commitSeq: 3 },
    { ...rename, commitSeq: 3 },
    { ...rename, incarnation: 1 },
    { ...rename, removedNodeIds: ["absent"] },
    { ...rename, delta: { ...rename.delta, messages: [answer] } },
    { ...preview, target: "REPLACE" },
    { ...preview, target: "BRANCH" },
    { ...preview, incarnation: 1 },
    { ...preview, commitSeq: 0 },
    { ...preview, turnId: "other" },
  ];
  for (const bad of invalid) {
    const { attempts, seen, stop, send } = subscribe();
    try {
      send(0, snapshot);
      send(0, preview);
      assert.ok(seen.at(-1)?.preview);
      send(0, bad);
      assert.equal(seen.at(-1), null);
      assert.equal(attempts[0].signal.aborted, true);
      attempts[0].callbacks.onClose?.();
      await wait(5);
      assert.equal(attempts.length, 2);
      send(1, { ...snapshot, incarnation: 2, commitSeq: 10 });
      send(0, preview);
      send(0, snapshot);
      assert.equal(seen.length, 4);
      assert.equal(seen.at(-1)?.commitSeq, 10);
      assert.equal(seen.at(-1)?.preview, null);
    } finally {
      stop();
    }
    assert.equal(attempts[1].signal.aborted, true);
  }
});

test("disconnect clears preview, reconnect starts from a snapshot and switching cancels pending retries", async () => {
  const { attempts, seen, stop, send } = subscribe();
  send(0, snapshot);
  send(0, preview);
  attempts[0].callbacks.onClose?.();
  assert.equal(seen.at(-1), null);
  await wait(1050);
  assert.equal(attempts.length, 2);
  send(1, { ...snapshot, preview });
  assert.equal(displayNodes(seen.at(-1)!).length, 2);
  send(1, { ...rename, commitSeq: 3 });
  stop();
  await wait(10);
  assert.equal(attempts.length, 2);
  assert.equal(attempts[1].signal.aborted, true);
});

test("reader cancels the response on a broken frame or an abort inside one batch", async () => {
  const valid = `event: snapshot\r\ndata: ${JSON.stringify(snapshot)}\r\n\r\n`;
  for (const broken of [true, false]) {
    const abort = new AbortController();
    let cancelled = 0;
    let received = 0;
    let errors = 0;
    let closed = 0;
    const body = new ReadableStream<Uint8Array>({
      start(controller) {
        const first = broken ? "event: node_commit\ndata: {bad\n\n" : valid;
        controller.enqueue(new TextEncoder().encode(first + valid));
      },
      cancel() {
        cancelled++;
      },
    });
    await sse<ConversationStreamEvent>(
      "conversations/chat/stream",
      {
        onMessage: () => {
          received++;
          abort.abort();
        },
        onError: () => {
          errors++;
        },
        onClose: () => {
          closed++;
        },
      },
      {
        prefixUrl: "https://example.invalid/api/",
        signal: abort.signal,
        fetch: async () => new Response(body, { headers: { "content-type": "text/event-stream" } }),
      },
    );
    assert.equal(cancelled, 1);
    assert.equal(received, broken ? 0 : 1);
    assert.equal(errors, broken ? 1 : 0);
    assert.equal(closed, 1);
    assert.equal(body.locked, false);
  }
});

test("same-preset drafts, history edits, and delayed first-send acknowledgement stay isolated", () => {
  const store = createStore<AppStoreState>()((...args) => ({
    ...createChatInputSlice(...args), settings: null, setSettings: () => {}, clockOffset: 0, setClockOffset: () => {},
  }));
  const { setText, clearDraft } = store.getState();
  setText("draft1", "sent");
  setText("draft2", "other");
  const sent = store.getState().drafts.draft1;
  setText("edit:draft1", "edited");
  clearDraft("edit:draft1");
  assert.equal(store.getState().drafts.draft1, sent);
  setText("draft1", "typed after click");
  clearDraft("draft1", sent);
  assert.equal(store.getState().drafts.draft1.text, "typed after click");
  clearDraft("draft1", store.getState().drafts.draft1);
  assert.deepEqual(Object.keys(store.getState().drafts), ["draft2"]);
});

test("a private change refreshes the shared options read, not the timeline or each streaming chunk", async () => {
  const client = new QueryClient();
  const draft = { ...initial, config: { chatModelId: "unchanged" } };
  const key = conversationOptionsKey(draft);
  let calls = 0;
  let available = true;
  let firstSignal: AbortSignal | undefined;
  const observer = new QueryObserver(client, {
    queryKey: key,
    queryFn: ({ signal }) => {
      if (++calls === 1) {
        firstSignal = signal;
        return new Promise<boolean>(() => {});
      }
      return Promise.resolve(available);
    },
  });
  const unsubscribe = observer.subscribe(() => {});
  let refresh: Promise<void> | undefined;
  const stream = subscribe((chat) => { refresh = refreshConversationOptions(client, chat); });
  try {
    stream.send(0, { ...snapshot, conversation: draft });
    for (let i = 0; i < 20; i++) stream.send(0, preview);
    assert.equal(calls, 1);
    const event = { type: "options_changed", incarnation: 0, commitSeq: 1 } as const;
    const streaming = stream.seen.at(-1)!;
    assert.equal(reduceConversation(streaming, event), streaming);
    assert.equal(reduceConversation(streaming, { ...event, incarnation: 1 }), null);
    assert.equal(reduceConversation(streaming, { ...event, commitSeq: 2 }), null);
    available = false;
    stream.send(0, event);
    await refresh;
    assert.equal(firstSignal?.aborted, true);
    assert.equal(calls, 2);
    assert.equal(observer.getCurrentResult().data, false);
    assert.equal(stream.seen.at(-1)?.preview, preview);
    available = true;
    stream.send(0, { ...rename, delta: { ...rename.delta, config: draft.config } });
    assert.equal(calls, 2);
    stream.send(0, { ...event, commitSeq: 2 });
    await refresh;
    assert.equal(observer.getCurrentResult().data, true);
    assert.equal(calls, 3);
    assert.equal(stream.seen.at(-1)?.commitSeq, 2);
  } finally {
    stream.stop();
    unsubscribe();
    client.clear();
  }
});

test("changing an endpoint refreshes only the approval hint for the acknowledged revision", () => {
  const state = reduceConversation(null, { ...snapshot, preview });
  assert.ok(state);
  const action = { type: "reply_action", incarnation: 0, commitSeq: 1, replyAction: "HANDOVER" } as const;
  const changed = reduceConversation(state, action);
  assert.ok(changed);
  assert.equal(changed.conversation.replyAction, "HANDOVER");
  assert.equal(changed.conversation.messages, state.conversation.messages);
  assert.equal(changed.preview, preview);
  assert.equal(reduceConversation(changed, { ...action, commitSeq: 2 }), null);
  assert.equal(reduceConversation(changed, { ...action, incarnation: 1 }), null);
});

test("stream reducer preserves delegated status, selectionStateVersion, prefixVersion and regenerateScope", () => {
  const delegatedQuestion: MessageNodeDto = {
    ...question,
    prefixVersion: "pref-q",
    regenerateScope: "scope-q",
    contextStatus: { ...status("m-q", "v1"), origin: "DELEGATED", delegated: true },
  };
  const orphanAnswer: MessageNodeDto = {
    ...answer,
    prefixVersion: "pref-a",
    regenerateScope: null,
    contextStatus: status("m-a", "v2"),
  };
  const state = apply(null, {
    ...snapshot,
    conversation: {
      ...initial,
      selectionStateVersion: "sel-v1",
      messages: [delegatedQuestion, orphanAnswer],
    },
  });
  assert.equal(state.conversation.selectionStateVersion, "sel-v1");
  assert.equal(state.conversation.messages[0].contextStatus?.delegated, true);
  assert.equal(state.conversation.messages[0].prefixVersion, "pref-q");
  assert.equal(state.conversation.messages[0].regenerateScope, "scope-q");
  assert.equal(state.conversation.messages[1].regenerateScope, null);
  // A pending-only commit need not replace the visible body or its context version.
  const confirmed = state.conversation.selectionStateVersion;
  const next = apply(state, {
    ...rename,
    delta: { ...initial, selectionStateVersion: "sel-v2", messages: [] },
  });
  assert.equal(next.conversation.selectionStateVersion, "sel-v2");
  assert.equal(confirmed, "sel-v1");
  assert.equal(next.conversation.messages[0].contextStatus?.origin, "DELEGATED");
});
