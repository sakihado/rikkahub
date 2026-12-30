import assert from "node:assert/strict";
import { test } from "node:test";
import {
  ConversationListController,
  toConversationSummaryUpdate,
  type ConversationPageParams,
} from "../app/hooks/use-conversation-list";
import type { ConversationDto, ConversationListDto, PagedResult } from "../app/types/dto";

class FakeDirectoryServer {
  readonly requests: ConversationPageParams[] = [];
  private items: ConversationListDto[];

  constructor(items: ConversationListDto[]) {
    this.items = [...items];
  }

  moveToFolder(id: string, folderId: string | null): void {
    this.items = this.items.map((item) => (item.id === id ? { ...item, folderId } : item));
  }

  deleteConversation(id: string): void {
    this.items = this.items.filter((item) => item.id !== id);
  }

  query(params: ConversationPageParams): PagedResult<ConversationListDto> {
    assert.ok(params.limit >= 1 && params.limit <= 100, `Expected bounded limit 1..100, got ${params.limit}`);
    this.requests.push({ ...params });

    const filtered = this.items
      .filter((item) => {
        if (params.folderId === "none") {
          if (item.folderId != null && item.folderId !== "") return false;
        } else if (params.folderId) {
          if (item.folderId !== params.folderId) return false;
        }
        if (params.assistantId && item.assistantId !== params.assistantId) {
          return false;
        }
        return true;
      })
      .sort((left, right) => {
        if (left.isPinned !== right.isPinned) return left.isPinned ? -1 : 1;
        if (right.updateAt !== left.updateAt) return right.updateAt - left.updateAt;
        return left.id < right.id ? -1 : left.id > right.id ? 1 : 0;
      });

    const slice = filtered.slice(params.offset, params.offset + params.limit);
    const nextOffset =
      params.offset + slice.length < filtered.length ? params.offset + slice.length : null;
    return {
      items: slice,
      hasMore: nextOffset !== null,
      nextOffset,
    };
  }
}

function makeFolderConversations(count: number, folderId: string): ConversationListDto[] {
  return Array.from({ length: count }, (_, index) => {
    const number = String(index + 1).padStart(3, "0");
    return {
      id: `conv-${number}`,
      assistantId: "preset-a",
      title: `Conversation ${number}`,
      isPinned: false,
      folderId,
      createAt: 1000 - index,
      updateAt: 1000 - index,
      isGenerating: false,
    };
  });
}

test("moving item #115 locally out of a 120-item folder drops unverified tail on bounded refresh and paginates to 119", async () => {
  const folderId = "folder-1";
  const server = new FakeDirectoryServer(makeFolderConversations(120, folderId));
  const controller = new ConversationListController({
    pageSize: 30,
    maxRefreshLimit: 100,
    initialFilter: { folderId, assistantId: null },
    fetchPage: async (params) => server.query(params),
  });

  await controller.start();
  await controller.loadMore();
  await controller.loadMore();
  await controller.loadMore();

  assert.equal(controller.getState().conversations.length, 120);
  assert.equal(controller.getState().hasMore, false);
  assert.ok(controller.getState().conversations.some((item) => item.id === "conv-115"));

  // Local move of #115 out of folder-1, followed by refreshList() as in handleMoveConversationToFolder.
  server.moveToFolder("conv-115", null);
  await controller.refreshList();

  const afterRefresh = controller.getState();
  const refreshRequest = server.requests.at(-1);
  assert.deepEqual(refreshRequest, { offset: 0, limit: 100, folderId });
  assert.equal(afterRefresh.conversations.length, 100);
  assert.equal(afterRefresh.hasMore, true);
  assert.equal(afterRefresh.conversations.some((item) => item.id === "conv-115"), false);

  // Subsequent loadMore fetches remaining 19 items and converges to exact 119 without ghost #115.
  await controller.loadMore();
  const afterLoadMore = controller.getState();
  assert.deepEqual(server.requests.at(-1), { offset: 100, limit: 30, folderId });
  assert.equal(afterLoadMore.conversations.length, 119);
  assert.equal(afterLoadMore.hasMore, false);
  assert.equal(afterLoadMore.conversations.some((item) => item.id === "conv-115"), false);
  assert.equal(afterLoadMore.conversations.some((item) => item.id === "conv-120"), true);

  controller.dispose();
});

test("SSE invalidation triggered by another client moving #115 out of a 120-item folder converges to 119", async () => {
  const folderId = "folder-remote";
  const server = new FakeDirectoryServer(makeFolderConversations(120, folderId));
  const invalidateSlot: { emit: (() => void) | null } = { emit: null };
  const scheduled: Array<() => void> = [];

  const controller = new ConversationListController({
    pageSize: 30,
    maxRefreshLimit: 100,
    initialFilter: { folderId, assistantId: null },
    fetchPage: async (params) => server.query(params),
    subscribeInvalidate: (listener) => {
      invalidateSlot.emit = listener;
      return () => {
        invalidateSlot.emit = null;
      };
    },
    scheduleTimer: (fn) => {
      scheduled.push(fn);
      return scheduled.length;
    },
    clearTimer: () => {},
  });

  await controller.start();
  await controller.loadMore();
  await controller.loadMore();
  await controller.loadMore();
  assert.equal(controller.getState().conversations.length, 120);

  // Another client moves conv-115 to Unfiled and server broadcasts conversation_list_invalidate.
  server.moveToFolder("conv-115", null);
  assert.ok(invalidateSlot.emit);
  invalidateSlot.emit();
  assert.equal(scheduled.length, 1);
  scheduled.pop()!();
  // Flush microtasks for the debounced async refresh.
  await new Promise((resolve) => setImmediate(resolve));

  assert.equal(controller.getState().conversations.length, 100);
  assert.equal(controller.getState().hasMore, true);
  assert.equal(controller.getState().conversations.some((item) => item.id === "conv-115"), false);

  await controller.loadMore();
  assert.equal(controller.getState().conversations.length, 119);
  assert.equal(controller.getState().hasMore, false);
  assert.equal(controller.getState().conversations.some((item) => item.id === "conv-115"), false);

  // Switching scope to Unfiled ("none") displays the moved conversation.
  await controller.setOptions({ filter: { folderId: "none", assistantId: null } });
  assert.deepEqual(
    controller.getState().conversations.map((item) => item.id),
    ["conv-115"],
  );

  controller.dispose();
});

test("in-flight refresh defers loadMore and ignores stale earlier loadMore responses", async () => {
  const folderId = "folder-race";
  const server = new FakeDirectoryServer(makeFolderConversations(120, folderId));
  const slowLoadMore: { release: (() => void) | null } = { release: null };

  const controller = new ConversationListController({
    pageSize: 30,
    maxRefreshLimit: 100,
    initialFilter: { folderId, assistantId: null },
    fetchPage: async (params) => {
      if (params.offset === 90 && slowLoadMore.release === null) {
        await new Promise<void>((resolve) => {
          slowLoadMore.release = resolve;
        });
      }
      return server.query(params);
    },
  });

  await controller.start();
  await controller.loadMore();
  await controller.loadMore();
  assert.equal(controller.getState().conversations.length, 90);

  // Start page 4 (offset=90) and hold it in flight while #115 is deleted and refresh runs.
  const staleLoadMore = controller.loadMore();
  assert.ok(slowLoadMore.release);
  server.deleteConversation("conv-115");

  const refreshPromise = controller.refreshList();
  // Calling loadMore while refresh is in flight defers instead of overlapping with stale offset.
  void controller.loadMore();
  await refreshPromise;
  // Wait for deferred loadMore to complete.
  await new Promise((resolve) => setImmediate(resolve));

  // Now release the old pre-refresh loadMore from the previous epoch; it must be ignored.
  slowLoadMore.release();
  await staleLoadMore;

  assert.equal(controller.getState().conversations.length, 119);
  assert.equal(controller.getState().hasMore, false);
  assert.equal(controller.getState().conversations.some((item) => item.id === "conv-115"), false);

  controller.dispose();
});

test("stream summary update removes open conversation when moved out of active folder filter", async () => {
  const folderId = "folder-active";
  const server = new FakeDirectoryServer(makeFolderConversations(3, folderId));
  const controller = new ConversationListController({
    pageSize: 30,
    maxRefreshLimit: 100,
    initialFilter: { folderId, assistantId: null },
    fetchPage: async (params) => server.query(params),
  });

  await controller.start();
  assert.deepEqual(
    controller.getState().conversations.map((item) => item.id),
    ["conv-001", "conv-002", "conv-003"],
  );

  const movedDto: ConversationDto = {
    id: "conv-002",
    assistantId: "preset-a",
    title: "Conversation 002",
    messages: [],
    isPinned: false,
    folderId: null,
    chatSuggestions: [],
    createAt: 999,
    updateAt: 1001,
    isGenerating: false,
    handoffs: [],
    maintenance: [],
    contextPolicy: { enabled: true, triggerTokens: 2000, keepRecentAgentSteps: 4, allowHandoff: true, targetPercent: 75, expansionPercent: 0 },
  };
  controller.updateConversationSummary(toConversationSummaryUpdate(movedDto));

  assert.deepEqual(
    controller.getState().conversations.map((item) => item.id),
    ["conv-001", "conv-003"],
  );

  controller.dispose();
});
