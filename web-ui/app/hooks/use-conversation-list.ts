import * as React from "react";

import api from "~/services/api";
import { EVENT_CONVERSATION_LIST_INVALIDATE, subscribeToEvent } from "~/services/events";
import type {
  ConversationDto,
  ConversationListDto,
  ConversationListInvalidateEventDto,
  PagedResult,
} from "~/types";

export interface UseConversationListOptions {
  pageSize?: number;
  maxRefreshLimit?: number;
  /** null = all, "none" = unfiled, otherwise a project UUID. */
  folderId?: string | null;
  assistantId?: string | null;
}

export interface ConversationListFilter {
  /** null = all, "none" = unfiled, otherwise a project UUID. */
  folderId: string | null;
  assistantId: string | null;
}

export interface ConversationSummaryUpdate {
  id: string;
  title: string;
  isPinned: boolean;
  createAt: number;
  updateAt: number;
  isGenerating: boolean;
  folderId?: string | null;
  assistantId?: string;
}

export interface ConversationListState {
  conversations: ConversationListDto[];
  loading: boolean;
  error: string | null;
  hasMore: boolean;
}

export interface ConversationPageParams {
  offset: number;
  limit: number;
  folderId?: string;
  assistantId?: string;
}

export interface ConversationListControllerDeps {
  pageSize?: number;
  maxRefreshLimit?: number;
  debounceMs?: number;
  initialFilter: ConversationListFilter;
  fetchPage: (params: ConversationPageParams) => Promise<PagedResult<ConversationListDto>>;
  subscribeInvalidate?: (listener: () => void) => () => void;
  scheduleTimer?: (fn: () => void, ms: number) => number;
  clearTimer?: (id: number) => void;
}

export interface UseConversationListResult {
  conversations: ConversationListDto[];
  loading: boolean;
  error: string | null;
  hasMore: boolean;
  loadMore: () => void;
  refreshList: () => void;
  updateConversationSummary: (update: ConversationSummaryUpdate) => void;
}

export function sortConversations(items: ConversationListDto[]): ConversationListDto[] {
  return [...items].sort((left, right) => {
    if (left.isPinned !== right.isPinned) {
      return left.isPinned ? -1 : 1;
    }
    if (right.updateAt !== left.updateAt) {
      return right.updateAt - left.updateAt;
    }
    return left.id < right.id ? -1 : left.id > right.id ? 1 : 0;
  });
}

export function mergeConversations(
  base: ConversationListDto[],
  incoming: ConversationListDto[],
): ConversationListDto[] {
  const conversationById = new Map(base.map((item) => [item.id, item]));
  for (const item of incoming) {
    conversationById.set(item.id, item);
  }
  return sortConversations(Array.from(conversationById.values()));
}

export function matchesConversationFilter(
  item: Pick<ConversationListDto, "folderId" | "assistantId">,
  filter: ConversationListFilter,
): boolean {
  if (filter.folderId === "none") {
    if (item.folderId != null && item.folderId !== "") return false;
  } else if (filter.folderId !== null) {
    if (item.folderId !== filter.folderId) return false;
  }
  if (filter.assistantId !== null && item.assistantId !== filter.assistantId) {
    return false;
  }
  return true;
}

export function applyConversationSummaryUpdate(
  prev: ConversationListDto[],
  update: ConversationSummaryUpdate,
  filter: ConversationListFilter,
): ConversationListDto[] {
  const index = prev.findIndex((item) => item.id === update.id);
  if (index === -1) return prev;
  const current = prev[index];
  const nextItem: ConversationListDto = {
    ...current,
    title: update.title,
    isPinned: update.isPinned,
    createAt: update.createAt,
    updateAt: update.updateAt,
    isGenerating: update.isGenerating,
    folderId: update.folderId !== undefined ? update.folderId : current.folderId,
    assistantId: update.assistantId !== undefined ? update.assistantId : current.assistantId,
  };
  if (!matchesConversationFilter(nextItem, filter)) {
    return prev.filter((item) => item.id !== update.id);
  }
  const next = [...prev];
  next[index] = nextItem;
  return sortConversations(next);
}

export class ConversationListController {
  private pageSize: number;
  private maxRefreshLimit: number;
  private readonly debounceMs: number;
  private filter: ConversationListFilter;
  private readonly fetchPage: ConversationListControllerDeps["fetchPage"];
  private readonly subscribeInvalidate?: ConversationListControllerDeps["subscribeInvalidate"];
  private readonly scheduleTimer: (fn: () => void, ms: number) => number;
  private readonly clearTimer: (id: number) => void;

  private state: ConversationListState = {
    conversations: [],
    loading: true,
    error: null,
    hasMore: false,
  };
  private listeners = new Set<() => void>();
  private nextOffset: number | null = 0;
  private requestEpoch = 0;
  private refreshing = false;
  private loadingMore = false;
  private pendingLoadMore = false;
  private refreshTimerId: number | null = null;
  private unsubscribeInvalidate: (() => void) | null = null;
  private disposed = false;

  constructor(deps: ConversationListControllerDeps) {
    this.pageSize = deps.pageSize ?? 30;
    this.maxRefreshLimit = deps.maxRefreshLimit ?? 100;
    this.debounceMs = deps.debounceMs ?? 250;
    this.filter = { ...deps.initialFilter };
    this.fetchPage = deps.fetchPage;
    this.subscribeInvalidate = deps.subscribeInvalidate;
    this.scheduleTimer =
      deps.scheduleTimer ?? ((fn, ms) => globalThis.setTimeout(fn, ms) as unknown as number);
    this.clearTimer =
      deps.clearTimer ?? ((id) => globalThis.clearTimeout(id as unknown as ReturnType<typeof setTimeout>));
  }

  getState(): ConversationListState {
    return this.state;
  }

  subscribe(listener: () => void): () => void {
    this.listeners.add(listener);
    return () => {
      this.listeners.delete(listener);
    };
  }

  start(): Promise<void> {
    this.disposed = false;
    if (this.subscribeInvalidate && !this.unsubscribeInvalidate) {
      this.unsubscribeInvalidate = this.subscribeInvalidate(() => {
        this.scheduleRefresh();
      });
    }
    return this.runRefresh(true);
  }

  dispose(): void {
    this.disposed = true;
    this.requestEpoch += 1;
    this.refreshing = false;
    this.loadingMore = false;
    this.pendingLoadMore = false;
    this.clearRefreshTimer();
    this.unsubscribeInvalidate?.();
    this.unsubscribeInvalidate = null;
  }

  setOptions(options: {
    pageSize?: number;
    maxRefreshLimit?: number;
    filter: ConversationListFilter;
  }): Promise<void> | null {
    const nextPageSize = options.pageSize ?? this.pageSize;
    const nextMaxRefreshLimit = options.maxRefreshLimit ?? this.maxRefreshLimit;
    const filterChanged =
      options.filter.folderId !== this.filter.folderId ||
      options.filter.assistantId !== this.filter.assistantId;
    const pagingChanged =
      nextPageSize !== this.pageSize || nextMaxRefreshLimit !== this.maxRefreshLimit;

    this.pageSize = nextPageSize;
    this.maxRefreshLimit = nextMaxRefreshLimit;
    this.filter = { ...options.filter };

    if (filterChanged) {
      this.clearRefreshTimer();
      this.pendingLoadMore = false;
      return this.runRefresh(true);
    }
    if (pagingChanged) {
      return this.runRefresh(false);
    }
    return null;
  }

  refreshList(): Promise<void> {
    this.clearRefreshTimer();
    return this.runRefresh(false);
  }

  scheduleRefresh(): void {
    if (this.disposed || this.refreshTimerId !== null) return;
    this.refreshTimerId = this.scheduleTimer(() => {
      this.refreshTimerId = null;
      void this.runRefresh(false);
    }, this.debounceMs);
  }

  updateConversationSummary(update: ConversationSummaryUpdate): void {
    const nextConversations = applyConversationSummaryUpdate(
      this.state.conversations,
      update,
      this.filter,
    );
    if (nextConversations === this.state.conversations) return;
    this.setState({
      ...this.state,
      conversations: nextConversations,
    });
  }

  loadMore(): Promise<void> {
    if (this.disposed || this.loadingMore) return Promise.resolve();
    if (this.refreshing) {
      this.pendingLoadMore = true;
      return Promise.resolve();
    }
    const offset = this.nextOffset;
    if (offset === null) return Promise.resolve();

    const epoch = this.requestEpoch;
    this.loadingMore = true;

    return this.fetchPage(this.buildParams(offset, this.pageSize))
      .then((data) => {
        if (this.disposed || epoch !== this.requestEpoch) return;
        this.nextOffset = data.nextOffset ?? null;
        this.setState({
          ...this.state,
          conversations: mergeConversations(this.state.conversations, data.items),
          hasMore: data.hasMore,
        });
      })
      .catch(() => {
        if (this.disposed || epoch !== this.requestEpoch) return;
        this.setState({
          ...this.state,
          hasMore: false,
        });
      })
      .finally(() => {
        if (epoch === this.requestEpoch) {
          this.loadingMore = false;
        }
      });
  }

  private runRefresh(reset: boolean): Promise<void> {
    if (this.disposed) return Promise.resolve();

    const loadedCount = reset ? 0 : this.state.conversations.length;
    const limit = Math.min(Math.max(this.pageSize, loadedCount), this.maxRefreshLimit);
    const epoch = ++this.requestEpoch;
    this.refreshing = true;
    this.loadingMore = false;
    if (reset) {
      this.pendingLoadMore = false;
    }

    if (reset || loadedCount === 0) {
      this.nextOffset = 0;
      this.setState({
        conversations: [],
        loading: true,
        error: null,
        hasMore: false,
      });
    } else if (this.state.error !== null) {
      this.setState({
        ...this.state,
        error: null,
      });
    }

    return this.fetchPage(this.buildParams(0, limit))
      .then((data) => {
        if (this.disposed || epoch !== this.requestEpoch) return;
        // Replace with the verified bounded prefix instead of keeping an unverified tail
        // past maxRefreshLimit; loadMore() pages forward from data.nextOffset when needed.
        this.nextOffset = data.nextOffset ?? null;
        this.setState({
          conversations: sortConversations(data.items),
          loading: false,
          error: null,
          hasMore: data.hasMore,
        });
      })
      .catch((err: Error) => {
        if (this.disposed || epoch !== this.requestEpoch) return;
        this.setState({
          ...this.state,
          loading: false,
          error: err.message || "加载会话失败",
        });
      })
      .finally(() => {
        if (epoch !== this.requestEpoch) return;
        this.refreshing = false;
        const shouldContinue =
          this.pendingLoadMore && !this.disposed && this.state.hasMore && this.nextOffset !== null;
        this.pendingLoadMore = false;
        if (shouldContinue) {
          void this.loadMore();
        }
      });
  }

  private buildParams(offset: number, limit: number): ConversationPageParams {
    return {
      offset,
      limit,
      ...(this.filter.folderId ? { folderId: this.filter.folderId } : {}),
      ...(this.filter.assistantId ? { assistantId: this.filter.assistantId } : {}),
    };
  }

  private clearRefreshTimer(): void {
    if (this.refreshTimerId !== null) {
      this.clearTimer(this.refreshTimerId);
      this.refreshTimerId = null;
    }
  }

  private setState(next: ConversationListState): void {
    this.state = next;
    for (const listener of this.listeners) {
      listener();
    }
  }
}

export function useConversationList({
  pageSize = 30,
  maxRefreshLimit = 100,
  folderId = null,
  assistantId = null,
}: UseConversationListOptions): UseConversationListResult {
  const controllerRef = React.useRef<ConversationListController | null>(null);
  if (controllerRef.current === null) {
    controllerRef.current = new ConversationListController({
      pageSize,
      maxRefreshLimit,
      initialFilter: { folderId, assistantId },
      fetchPage: (params) =>
        api.get<PagedResult<ConversationListDto>>("conversations/paged", {
          searchParams: { ...params },
        }),
      subscribeInvalidate: (listener) =>
        subscribeToEvent<ConversationListInvalidateEventDto>(
          EVENT_CONVERSATION_LIST_INVALIDATE,
          listener,
        ),
      scheduleTimer: (fn, ms) => window.setTimeout(fn, ms),
      clearTimer: (id) => window.clearTimeout(id),
    });
  }
  const controller = controllerRef.current;

  const state = React.useSyncExternalStore(
    React.useCallback((listener) => controller.subscribe(listener), [controller]),
    () => controller.getState(),
    () => controller.getState(),
  );

  const startedRef = React.useRef(false);
  React.useEffect(() => {
    startedRef.current = true;
    void controller.start();
    return () => {
      startedRef.current = false;
      controller.dispose();
    };
  }, [controller]);

  React.useEffect(() => {
    if (!startedRef.current) return;
    void controller.setOptions({
      pageSize,
      maxRefreshLimit,
      filter: { folderId, assistantId },
    });
  }, [assistantId, controller, folderId, maxRefreshLimit, pageSize]);

  const loadMore = React.useCallback(() => {
    void controller.loadMore();
  }, [controller]);

  const refreshList = React.useCallback(() => {
    void controller.refreshList();
  }, [controller]);

  const updateConversationSummary = React.useCallback(
    (update: ConversationSummaryUpdate) => {
      controller.updateConversationSummary(update);
    },
    [controller],
  );

  return {
    conversations: state.conversations,
    loading: state.loading,
    error: state.error,
    hasMore: state.hasMore,
    loadMore,
    refreshList,
    updateConversationSummary,
  };
}

export function toConversationSummaryUpdate(
  conversation: ConversationDto,
): ConversationSummaryUpdate {
  return {
    id: conversation.id,
    title: conversation.title,
    isPinned: conversation.isPinned,
    createAt: conversation.createAt,
    updateAt: conversation.updateAt,
    isGenerating: conversation.isGenerating,
    folderId: conversation.folderId ?? null,
    assistantId: conversation.assistantId,
  };
}
