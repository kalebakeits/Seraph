import { useEffect } from 'react';
import { useQueryClient } from '@tanstack/react-query';
import { seraphEmitter, type SyncStatus } from '../services/ble/nativeModule';

/**
 * Invalidates all queries when a native sync completes so every screen
 * refreshes from DB. Holds no state, so per-batch progress events don't
 * re-render the tree.
 */
export function useRefreshOnSyncComplete(): void {
  const queryClient = useQueryClient();

  useEffect(() => {
    const sub = seraphEmitter.addListener('onSyncStateChange', (event: SyncStatus) => {
      if (event.status === 'complete') {
        void queryClient.invalidateQueries();
      }
    });

    return () => {
      sub.remove();
    };
  }, [queryClient]);
}
