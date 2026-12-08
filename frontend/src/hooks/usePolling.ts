import { useCallback, useEffect, useRef, useState } from 'react';

export interface PollingState<T> {
  data: T | null;
  error: Error | null;
  loading: boolean;
  /** Fetch again now; the interval keeps its own rhythm. */
  refresh: () => Promise<void>;
  /** Replace the data, e.g. with a fresher copy from another call. */
  setData: (data: T) => void;
}

/**
 * Calls `fetcher` on mount, whenever `deps` change, and every `intervalMs` (0 = once) while the tab is visible.
 * Stale responses from an earlier request are dropped.
 */
export function usePolling<T>(
  fetcher: (signal: AbortSignal) => Promise<T>,
  intervalMs: number,
  deps: unknown[],
): PollingState<T> {
  const [data, setData] = useState<T | null>(null);
  const [error, setError] = useState<Error | null>(null);
  const [loading, setLoading] = useState(true);
  const fetcherRef = useRef(fetcher);
  fetcherRef.current = fetcher;
  const seq = useRef(0);
  const controller = useRef<AbortController | null>(null);

  const run = useCallback(async () => {
    const mine = ++seq.current;
    controller.current?.abort();
    const ctrl = new AbortController();
    controller.current = ctrl;
    try {
      const result = await fetcherRef.current(ctrl.signal);
      if (mine === seq.current) {
        setData(result);
        setError(null);
      }
    } catch (e) {
      if (e instanceof DOMException && e.name === 'AbortError') return;
      if (mine === seq.current) setError(e as Error);
    } finally {
      if (mine === seq.current) setLoading(false);
    }
  }, []);

  useEffect(() => {
    setLoading(true);
    setData(null);
    void run();
    if (!intervalMs) return () => controller.current?.abort();
    const timer = window.setInterval(() => {
      if (document.visibilityState === 'visible') void run();
    }, intervalMs);
    return () => {
      window.clearInterval(timer);
      controller.current?.abort();
    };
  }, [run, intervalMs, ...deps]);

  return { data, error, loading, refresh: run, setData };
}
