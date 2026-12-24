import * as React from "react";

import api from "~/services/api";
import { EVENT_FOLDERS, subscribeToEvent } from "~/services/events";
import type { FolderDto, FolderListEventDto } from "~/types";

export interface UseFoldersResult {
  folders: FolderDto[];
  selectedFolderId: string | null;
  setSelectedFolderId: React.Dispatch<React.SetStateAction<string | null>>;
  loading: boolean;
  refreshFolders: () => Promise<void>;
  createFolder: (name: string) => Promise<FolderDto>;
  renameFolder: (id: string, name: string) => Promise<void>;
  deleteFolder: (id: string) => Promise<void>;
  moveConversationToFolder: (conversationId: string, folderId: string | null) => Promise<void>;
}

/** A preset change never changes the project being browsed. */
export function useFolders(): UseFoldersResult {
  const [folders, setFolders] = React.useState<FolderDto[]>([]);
  const [selectedFolderId, setSelectedFolderId] = React.useState<string | null>(null);
  const [loading, setLoading] = React.useState(false);
  const requestEpochRef = React.useRef(0);
  const applyFolders = React.useCallback((data: FolderDto[]) => {
    setFolders(data);
    setSelectedFolderId((id) =>
      id === "none" || data.some((project) => project.id === id) ? id : null,
    );
  }, []);

  const refreshFolders = React.useCallback(async () => {
    const epoch = ++requestEpochRef.current;
    setLoading(true);
    try {
      const data = await api.get<FolderDto[]>("folders");
      if (epoch !== requestEpochRef.current) return;
      applyFolders(data);
    } finally {
      if (epoch === requestEpochRef.current) {
        setLoading(false);
      }
    }
  }, [applyFolders]);

  React.useEffect(() => {
    void refreshFolders();
    return subscribeToEvent<FolderListEventDto>(EVENT_FOLDERS, (data) => {
      // Never let a delayed GET overwrite a newer SSE snapshot.
      ++requestEpochRef.current;
      setLoading(false);
      applyFolders(data.folders);
    });
  }, [applyFolders, refreshFolders]);

  const createFolder = React.useCallback(
    async (name: string) => {
      const folder = await api.post<FolderDto>("folders", { name });
      await refreshFolders();
      return folder;
    },
    [refreshFolders],
  );

  const renameFolder = React.useCallback(
    async (id: string, name: string) => {
      await api.post<{ status: string }>(`folders/${id}/rename`, { name });
      await refreshFolders();
    },
    [refreshFolders],
  );

  const deleteFolder = React.useCallback(
    async (id: string) => {
      await api.delete<Record<string, never>>(`folders/${id}`, {
        parseJson: (raw) => (raw ? JSON.parse(raw) : {}),
      });
      setSelectedFolderId((current) => (current === id ? null : current));
      await refreshFolders();
    },
    [refreshFolders],
  );

  const moveConversationToFolder = React.useCallback(
    async (conversationId: string, folderId: string | null) => {
      await api.post<{ status: string }>(`conversations/${conversationId}/folder`, {
        folderId,
      });
    },
    [],
  );

  return {
    folders,
    selectedFolderId,
    setSelectedFolderId,
    loading,
    refreshFolders,
    createFolder,
    renameFolder,
    deleteFolder,
    moveConversationToFolder,
  };
}
