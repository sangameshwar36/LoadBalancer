import { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState, type ReactNode } from 'react';

export type ToastTone = 'success' | 'info' | 'warning' | 'error';

export interface Toast {
  id: number;
  tone: ToastTone;
  title: string;
  message?: string;
}

interface ToastApi {
  show: (tone: ToastTone, title: string, message?: string) => void;
  dismiss: (id: number) => void;
}

const ToastContext = createContext<ToastApi | null>(null);

const TONES: Record<ToastTone, { box: string; icon: string }> = {
  success: { box: 'bg-green-50 text-green-900 ring-green-200', icon: '✓' },
  info: { box: 'bg-blue-50 text-blue-900 ring-blue-200', icon: 'ℹ' },
  warning: { box: 'bg-amber-50 text-amber-900 ring-amber-200', icon: '!' },
  error: { box: 'bg-red-50 text-red-900 ring-red-200', icon: '✕' },
};

/** Auto-dismiss after this long (errors stay twice as long). */
export const TOAST_MS = 5_000;

export function ToastProvider({ children }: { children: ReactNode }) {
  const [toasts, setToasts] = useState<Toast[]>([]);
  const nextId = useRef(1);
  const timers = useRef(new Map<number, number>());

  const dismiss = useCallback((id: number) => {
    setToasts((t) => t.filter((x) => x.id !== id));
    const timer = timers.current.get(id);
    if (timer) window.clearTimeout(timer);
    timers.current.delete(id);
  }, []);

  const show = useCallback(
    (tone: ToastTone, title: string, message?: string) => {
      const id = nextId.current++;
      // Keep at most 4 on screen; the same title replaces its older copy instead of stacking.
      setToasts((t) => [...t.filter((x) => x.title !== title).slice(-3), { id, tone, title, message }]);
      timers.current.set(id, window.setTimeout(() => dismiss(id), tone === 'error' ? TOAST_MS * 2 : TOAST_MS));
    },
    [dismiss],
  );

  useEffect(() => {
    const all = timers.current;
    return () => all.forEach((t) => window.clearTimeout(t));
  }, []);

  const api = useMemo(() => ({ show, dismiss }), [show, dismiss]);

  return (
    <ToastContext.Provider value={api}>
      {children}
      <div aria-live="polite" className="pointer-events-none fixed inset-x-0 bottom-0 z-[60] flex flex-col items-center gap-2 p-4 sm:items-end">
        {toasts.map((t) => (
          <div
            key={t.id}
            role={t.tone === 'error' || t.tone === 'warning' ? 'alert' : 'status'}
            data-tone={t.tone}
            className={`pointer-events-auto flex w-full max-w-sm items-start gap-3 rounded-lg px-4 py-3 text-sm shadow-lg ring-1 ${TONES[t.tone].box}`}
          >
            <span aria-hidden="true" className="mt-0.5 font-bold">
              {TONES[t.tone].icon}
            </span>
            <div className="flex-1">
              <p className="font-medium">{t.title}</p>
              {t.message && <p className="mt-0.5 opacity-90">{t.message}</p>}
            </div>
            <button onClick={() => dismiss(t.id)} className="opacity-60 hover:opacity-100" aria-label="Dismiss notification">
              ✕
            </button>
          </div>
        ))}
      </div>
    </ToastContext.Provider>
  );
}

/** Toasts from anywhere under {@link ToastProvider}; a no-op outside it (e.g. isolated component tests). */
export function useToast(): ToastApi {
  return useContext(ToastContext) ?? NOOP;
}

const NOOP: ToastApi = { show: () => {}, dismiss: () => {} };
