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

interface ConversationSummaryUpdate {
  id: string;
  title: string;
  isPinned: boolean;
  createAt: number;
  updateAt: number;
  isGenerating: boolean;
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

export function useConversationList({
  pageSize = 30,
  maxRefreshLimit = 100,
  folderId = null,
  assistantId = null,
}: UseConversationListOptions): UseConversationListResult {
  const [conversations, setConversations] = React.useState<ConversationListDto[]>([]);
  const [loading, setLoading] = React.useState(true);
  const [error, setError] = React.useState<string | null>(null);
  const [hasMore, setHasMore] = React.useState(false);
  const [refreshToken, setRefreshToken] = React.useState(0);
  const nextOffsetRef = React.useRef<number | null>(0);
  const filters = React.useMemo(
    () => ({
      ...(folderId ? { folderId } : {}),
      ...(assistantId ? { assistantId } : {}),
    }),
    [folderId, assistantId],
  );
  const conversationsRef = React.useRef<ConversationListDto[]>([]);
  const previousFilters = React.useRef(filters);
  const refreshTimerRef = React.useRef<number | null>(null);
  const listRequestEpochRef = React.useRef(0);

  const sortConversations = React.useCallback((items: ConversationListDto[]) => {
    return [...items].sort((left, right) => {
      if (left.isPinned !== right.isPinned) {
        return left.isPinned ? -1 : 1;
      }
      return right.updateAt - left.updateAt;
    });
  }, []);

  const mergeConversations = React.useCallback(
    (base: ConversationListDto[], incoming: ConversationListDto[]) => {
      const conversationById = new Map(base.map((item) => [item.id, item]));
      for (const item of incoming) {
        conversationById.set(item.id, item);
      }
      return sortConversations(Array.from(conversationById.values()));
    },
    [sortConversations],
  );

  const refreshConversations = React.useCallback(
    (previous: ConversationListDto[], incoming: ConversationListDto[], replaceCount: number) => {
      const incomingIds = new Set(incoming.map((item) => item.id));
      const tail = previous.slice(replaceCount).filter((item) => !incomingIds.has(item.id));
      return sortConversations([...incoming, ...tail]);
    },
    [sortConversations],
  );

  const refreshList = React.useCallback(() => {
    setRefreshToken((token) => token + 1);
  }, []);

  const scheduleListRefresh = React.useCallback(() => {
    if (refreshTimerRef.current !== null) return;
    refreshTimerRef.current = window.setTimeout(() => {
      refreshTimerRef.current = null;
      refreshList();
    }, 250);
  }, [refreshList]);

  const updateConversationSummary = React.useCallback(
    (update: ConversationSummaryUpdate) => {
      setConversations((prev) =>
        sortConversations(
          prev.map((item) =>
            item.id === update.id
              ? {
                  ...item,
                  title: update.title,
                  isPinned: update.isPinned,
                  createAt: update.createAt,
                  updateAt: update.updateAt,
                  isGenerating: update.isGenerating,
                }
              : item,
          ),
        ),
      );
    },
    [sortConversations],
  );

  React.useEffect(() => {
    conversationsRef.current = conversations;
  }, [conversations]);

  React.useEffect(() => {
    return () => {
      if (refreshTimerRef.current !== null) {
        window.clearTimeout(refreshTimerRef.current);
        refreshTimerRef.current = null;
      }
    };
  }, []);

  React.useEffect(() => {
    return subscribeToEvent<ConversationListInvalidateEventDto>(
      EVENT_CONVERSATION_LIST_INVALIDATE,
      scheduleListRefresh,
    );
  }, [scheduleListRefresh]);

  React.useEffect(() => {
    let active = true;
    const scopeChanged = previousFilters.current !== filters;
    previousFilters.current = filters;

    const loadedCount = scopeChanged ? 0 : conversationsRef.current.length;
    const limit = Math.min(Math.max(pageSize, loadedCount), maxRefreshLimit);
    const requestEpoch = ++listRequestEpochRef.current;

    if (scopeChanged || loadedCount === 0) {
      setLoading(true);
      setConversations([]);
      nextOffsetRef.current = 0;
      setHasMore(false);
    }

    setError(null);

    api
      .get<PagedResult<ConversationListDto>>("conversations/paged", {
        searchParams: { offset: 0, limit, ...filters },
      })
      .then((data) => {
        if (!active || requestEpoch !== listRequestEpochRef.current) return;

        if (scopeChanged || loadedCount === 0) {
          setConversations(sortConversations(data.items));
        } else {
          setConversations((prev) => refreshConversations(prev, data.items, limit));
        }
        nextOffsetRef.current = data.nextOffset ?? null;
        setHasMore(data.hasMore);
      })
      .catch((err: Error) => {
        if (!active || requestEpoch !== listRequestEpochRef.current) return;
        setError(err.message || "加载会话失败");
      })
      .finally(() => {
        if (!active || requestEpoch !== listRequestEpochRef.current) return;
        setLoading(false);
      });

    return () => {
      active = false;
    };
  }, [filters, maxRefreshLimit, pageSize, refreshConversations, refreshToken, sortConversations]);

  const loadMore = React.useCallback(() => {
    const offset = nextOffsetRef.current;
    if (offset === null) return;

    const requestEpoch = listRequestEpochRef.current;

    api
      .get<PagedResult<ConversationListDto>>("conversations/paged", {
        searchParams: {
          offset,
          limit: pageSize,
          ...filters,
        },
      })
      .then((data) => {
        if (requestEpoch !== listRequestEpochRef.current) return;

        setConversations((prev) => mergeConversations(prev, data.items));
        nextOffsetRef.current = data.nextOffset ?? null;
        setHasMore(data.hasMore);
      })
      .catch(() => {
        if (requestEpoch !== listRequestEpochRef.current) return;
        setHasMore(false);
      });
  }, [filters, mergeConversations, pageSize]);

  return {
    conversations,
    loading,
    error,
    hasMore,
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
  };
}
